package app.tanto.spike

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Slice 2 production supervisor, Slice 4 daemon child: specialUse
// FGS owning exactly one child — the pinned PRoot running the
// daemon guest inside the installed Ubuntu rootfs (ChildResolver).
// All transitions serialize on one executor; child wait/drain threads
// only post events back. Policy lives in SupervisorCore, persistence
// in SupervisorStore; this class is the Android shell around them.
//
// Invariants:
//  - desiredRunning changes only on explicit START / STOP. RESUME,
//    boot, and sticky respawn are nudges: ensure running iff
//    already desired, never resurrect after an explicit stop.
//  - locks held iff SupervisorPolicy.locksHeld(state); terminal
//    failure, preflight refusal, and stop always release them.
//  - fail-closed spawn: missing PRoot/loader/rootfs/pack marker/
//    bootstrap marker refuses to FAILED with the reason in the
//    status detail — no placeholder child, no phantom RUNNING.
//  - no orphan children: stop is verified dead (bounded
//    rechecks, never clean over a live child) even if the
//    exit event is lost, onDestroy SIGKILLs the PRoot parent
//    (PRoot ignores SIGTERM; tracees die via PTRACE_O_EXITKILL,
//    --kill-on-exit covers leader exit), a post-fork failure
//    destroys the just-spawned child before any respawn, and a
//    fresh process reconciles persisted state and sweeps a
//    cmdline-verified daemon orphan instead of claiming RUNNING
//    for a child it does not own.
//  - child-exit events are accepted by process identity, so the
//    exit stop is waiting for can never be dropped as "stale";
//    generation only invalidates backoff timers.
class SupervisorService : Service() {

    private lateinit var store: SupervisorStore
    private val executor: ScheduledExecutorService =
        Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "tanto-supervisor").apply { isDaemon = true }
        }

    // Executor-thread-only mutable state (except @Volatile mirrors read
    // by onTaskRemoved / onDestroy).
    @Volatile private var snapshot = SupervisorSnapshot()
    // @Volatile + [destroyed]: onDestroy (main thread) and
    // spawnChild (executor thread) race. spawnChild publishes
    // child, then reads destroyed; onDestroy sets destroyed, then
    // reads child. Volatile ordering guarantees at least one side
    // sees the other, so a child forked during destruction is
    // always killed by somebody -- never leaked as an orphan.
    @Volatile private var child: Process? = null
    @Volatile private var destroyed: Boolean = false
    // Process the stop-verification chain is already running for,
    // so a repeat stop cannot start a second chain that would
    // burn the recheck bound at double speed. Executor-only.
    private var stopVerifyFor: Process? = null
    private var childStartedAtMs: Long = 0
    private var spawnsThisSession: Int = 0
    private var backoffFuture: ScheduledFuture<*>? = null
    @Volatile private var generation: Long = 0
    @Volatile private var foreground: Boolean = false

    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        store = SupervisorStore.inFilesDir(filesDir)
        val persisted = store.load()
        sweepDaemonOrphan(persisted)
        // Reconcile before anything can read us as RUNNING: a fresh
        // process owns no child, whatever was persisted.
        snapshot = SupervisorPolicy.recoveredSnapshot(persisted)
        try {
            store.save(snapshot)
            store.log(
                "supervisor",
                "recovered persistedState=${persisted.state} " +
                    "persistedPid=${persisted.childPid} -> ${snapshot.statusLine()}",
            )
        } catch (_: Exception) {
            // In-memory reconciliation still stands; a durable-write
            // failure must not crash service creation.
        }
        captureExitReason()
    }

    // A previous process may have died leaving the PRoot daemon
    // behind. Kill it only when its cmdline proves it is this
    // daemon (DaemonOrphan); a reused pid or an unreadable cmdline
    // is never touched. Runs on the main thread in onCreate, but
    // is one small /proc read plus a signal — no waiting.
    private fun sweepDaemonOrphan(persisted: SupervisorSnapshot) {
        val pid = persisted.childPid
        if (pid <= 0 || pid > Int.MAX_VALUE) return
        val cmdline = try {
            File("/proc/$pid/cmdline").readText()
        } catch (_: Exception) {
            return // dead already, or not ours to inspect
        }
        val prootPath = File(
            applicationInfo.nativeLibraryDir, ChildResolver.PROOT_NAME,
        ).absolutePath
        val rootfsPath = PackLayout(filesDir).rootfs.absolutePath
        if (DaemonOrphan.matchesDaemon(cmdline, prootPath, rootfsPath)) {
            store.log(
                "supervisor",
                "killing daemon orphan pid=$pid from previous process",
            )
            try {
                android.os.Process.killProcess(pid.toInt())
            } catch (_: Exception) {
                // Already gone; recovery proceeds either way.
            }
        } else {
            store.log(
                "supervisor",
                "persisted pid=$pid is not a daemon orphan; left alone",
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (action != ACTION_STOP) {
            // startForegroundService contract: promote synchronously,
            // before any executor work, or the system kills us.
            ensureForeground()
        }
        executor.execute {
            when (action) {
                ACTION_START -> startSupervision(explicit = true, source = "ui")
                ACTION_RESUME -> startSupervision(
                    explicit = false,
                    source = intent?.getStringExtra(EXTRA_SOURCE) ?: "resume",
                )
                ACTION_STOP -> stopSupervision(source = "ui/notification")
                // Sticky respawn after process death: intent is null.
                // Resume only if persisted intent says so.
                else -> {
                    // Sticky respawn is a nudge, same gate as RESUME.
                    store.log("supervisor", "sticky respawn desired=${snapshot.desiredRunning}")
                    startSupervision(explicit = false, source = "sticky")
                }
            }
        }
        return if (action == ACTION_STOP) START_NOT_STICKY else START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swipe-away must not clear desired state or kill supervision:
        // the FGS is the product, the task is just a window onto it.
        store.log(
            "supervisor",
            "task removed desired=${snapshot.desiredRunning} state=${snapshot.state}",
        )
        if (!snapshot.desiredRunning) stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        // Never leave an orphan child behind a dead supervisor.
        // SIGKILL, not SIGTERM: the PRoot child ignores SIGTERM
        // and onDestroy has no grace window left. No clean state
        // is persisted here: the kill is sent, not confirmed, and
        // the persisted pid is what a later process sweeps by.
        // Tracees die via PTRACE_O_EXITKILL when the parent dies.
        destroyed = true
        generation++
        backoffFuture?.cancel(false)
        child?.let {
            store.log(
                "supervisor",
                "service destroyed, killing child pid=${snapshot.childPid} " +
                    "(kill unconfirmed)",
            )
            it.destroyForcibly()
        }
        child = null
        releaseLocks()
        executor.shutdownNow()
        super.onDestroy()
    }

    // ---- executor-thread state machine ----

    private fun startSupervision(explicit: Boolean, source: String) {
        val childActive = child?.isAlive == true ||
            backoffFuture?.let { !it.isDone } == true
        when (
            SupervisorPolicy.startDecision(
                explicit = explicit,
                desiredRunning = snapshot.desiredRunning,
                state = snapshot.state,
                childActive = childActive,
            )
        ) {
            SupervisorPolicy.StartDecision.REFUSE_NOT_DESIRED -> {
                // RESUME/boot/sticky after an explicit stop: intent
                // is not ours to write. Shut down only when nothing
                // is being supervised or stopped.
                store.log(
                    "supervisor",
                    "resume ignored, not desired source=$source state=${snapshot.state}",
                )
                if (snapshot.state == SupervisorState.IDLE ||
                    snapshot.state == SupervisorState.FAILED
                ) {
                    if (snapshot.state != SupervisorState.IDLE) {
                        transition(SupervisorState.IDLE, "resume ignored, not desired")
                    }
                    shutdownService()
                }
                return
            }
            SupervisorPolicy.StartDecision.ALREADY_ACTIVE -> {
                // Duplicate start (boot + sticky + UI racing) is a
                // no-op, never a second child. An explicit start
                // still records intent.
                if (explicit && !snapshot.desiredRunning) {
                    update { it.copy(desiredRunning = true) }
                }
                store.log(
                    "supervisor",
                    "start ignored, already ${snapshot.state} source=$source",
                )
                return
            }
            SupervisorPolicy.StartDecision.DEFER_UNTIL_STOP -> {
                // Rapid stop -> start: old child may still be dying.
                // Record intent; stop finalization runs the deferred
                // start. Never run two children.
                update { it.copy(desiredRunning = true) }
                store.log(
                    "supervisor",
                    "start deferred until stop finalizes source=$source",
                )
                return
            }
            SupervisorPolicy.StartDecision.SPAWN -> Unit
        }
        generation++
        spawnsThisSession = 0
        backoffFuture?.cancel(false)
        backoffFuture = null
        // Explicit start and boot/resume both get a fresh failure
        // budget: FAILED is terminal for that run, not forever.
        // Only explicit start writes desired intent; a resume that
        // reached SPAWN already had it set.
        update {
            it.copy(
                desiredRunning = if (explicit) true else it.desiredRunning,
                consecutiveFailures = 0,
                detail = "start source=$source explicit=$explicit",
            )
        }
        store.log("supervisor", "start source=$source explicit=$explicit")
        // Recovered STARTING (fresh process, desired, no child yet)
        // is already the right state; every other spawn path must
        // transition into it.
        if (snapshot.state != SupervisorState.STARTING &&
            !transition(SupervisorState.STARTING, "start source=$source")
        ) {
            return
        }
        spawnChild()
    }

    private fun stopSupervision(source: String) {
        generation++
        backoffFuture?.cancel(false)
        backoffFuture = null
        update { it.copy(desiredRunning = false, detail = "stop source=$source") }
        store.log("supervisor", "stop source=$source state=${snapshot.state}")
        val proc = child
        when (
            SupervisorPolicy.stopDecision(
                state = snapshot.state,
                hasLiveChild = proc?.isAlive == true,
            )
        ) {
            SupervisorPolicy.StopDecision.ALREADY_STOPPING -> {
                // Idempotent: the first stop's grace/deadline tasks
                // own finalization; a repeat stop only re-clears
                // desired intent (cancelling any deferred start).
                store.log("supervisor", "stop already in progress source=$source")
                return
            }
            SupervisorPolicy.StopDecision.FINALIZE_NOW -> {
                child = null
                update { it.copy(childPid = -1) }
                if (snapshot.state != SupervisorState.IDLE) {
                    transition(SupervisorState.IDLE, "stopped, no live child")
                }
                shutdownService()
                return
            }
            SupervisorPolicy.StopDecision.STOP_CHILD -> Unit
        }
        // proc is live here (stopDecision checked).
        val stopping = proc!!
        transition(SupervisorState.STOPPING, "stop source=$source")
        stopping.destroy()
        // PRoot ignores SIGTERM, so the grace kill is the expected
        // path for the daemon, not an anomaly: SIGKILL the PRoot
        // parent and its tracees die via PTRACE_O_EXITKILL.
        executor.schedule({
            if (snapshot.state == SupervisorState.STOPPING &&
                child === stopping && stopping.isAlive
            ) {
                store.log("supervisor", "child ignored SIGTERM, forcing kill")
                stopping.destroyForcibly()
            }
        }, SupervisorPolicy.STOP_GRACE_MS, TimeUnit.MILLISECONDS)
        // Verification backstop (ChildTerminationPolicy): the
        // waiter thread's exit event is the fast path, but it can
        // be lost or dropped as stale, and SIGKILL itself is not
        // proof of death. Verify on a bounded schedule; never
        // finalize clean -- IDLE, shutdown, deferred respawn --
        // while this child is still alive.
        if (stopVerifyFor !== stopping) {
            stopVerifyFor = stopping
            executor.schedule(
                { verifyStop(stopping, rechecksDone = 0) },
                SupervisorPolicy.STOP_GRACE_MS +
                    ChildTerminationPolicy.VERIFY_MARGIN_MS,
                TimeUnit.MILLISECONDS,
            )
        }
    }

    // Executor thread. One verification round for a stopping
    // child; see ChildTerminationPolicy for the verdict contract.
    // Parent process only: PRoot tracee death is not observed
    // here and is not claimed.
    private fun verifyStop(proc: Process, rechecksDone: Int) {
        if (destroyed || snapshot.state != SupervisorState.STOPPING ||
            child !== proc
        ) {
            // Exit path or onDestroy already owns finalization.
            if (stopVerifyFor === proc) stopVerifyFor = null
            return
        }
        when (ChildTerminationPolicy.verdict(proc.isAlive, rechecksDone)) {
            ChildTerminationPolicy.StopVerdict.FINALIZE_CLEAN -> {
                stopVerifyFor = null
                child = null
                update {
                    it.copy(
                        childKind = ChildKind.NONE,
                        childPid = -1,
                        detail = "stop verified: child dead",
                    )
                }
                store.log("supervisor", "stop verified: child dead")
                // Deferred start (if any) runs inside finalizeStop
                // only now that the old child is confirmed dead:
                // never two child trees.
                finalizeStop()
            }
            ChildTerminationPolicy.StopVerdict.RECHECK_UNCONFIRMED -> {
                proc.destroyForcibly()
                update {
                    it.copy(
                        detail = "stop unconfirmed: child pid=${it.childPid} " +
                            "still alive after SIGKILL " +
                            "(recheck ${rechecksDone + 1}/" +
                            "${ChildTerminationPolicy.MAX_RECHECKS})",
                    )
                }
                store.log(
                    "supervisor",
                    "stop unconfirmed: child still alive after SIGKILL, " +
                        "re-killing and re-checking",
                )
                executor.schedule(
                    { verifyStop(proc, rechecksDone + 1) },
                    ChildTerminationPolicy.RECHECK_MS,
                    TimeUnit.MILLISECONDS,
                )
            }
            ChildTerminationPolicy.StopVerdict.FAIL_UNCONFIRMED -> {
                stopVerifyFor = null
                proc.destroyForcibly()
                // child reference and persisted pid are retained
                // on purpose: onDestroy re-kills via the reference,
                // and a later process can sweep by the pid. FAILED
                // with the kill unconfirmed -- not clean IDLE.
                store.log(
                    "supervisor",
                    "stop failed unconfirmed: child still alive after " +
                        "SIGKILL bound exhausted",
                )
                transition(
                    SupervisorState.FAILED,
                    "stop unconfirmed: child still alive after SIGKILL",
                )
                shutdownService()
            }
        }
    }
    
    // STOPPING (or a stopped child exit) has completed: land in
    // IDLE, then run a deferred start if one recorded intent
    // during the stop, else shut the service down.
    private fun finalizeStop() {
        stopVerifyFor = null
        if (snapshot.state != SupervisorState.IDLE) {
            transition(SupervisorState.IDLE, "stop finalized")
        }
        when (SupervisorPolicy.afterStopFinalized(snapshot.desiredRunning)) {
            SupervisorPolicy.AfterStop.RESTART_DEFERRED_START -> {
                store.log("supervisor", "running deferred start after stop")
                startSupervision(explicit = true, source = "deferred-start")
            }
            SupervisorPolicy.AfterStop.SHUTDOWN -> shutdownService()
        }
    }

    private fun spawnChild() {
        if (destroyed) {
            store.log("supervisor", "spawn refused: service destroyed")
            return
        }
        val gen = generation
        // Pre-spawn sweep: a live owned child here means an earlier
        // invariant broke. Kill it and take the backoff path so the
        // SIGKILL lands before any respawn — never two trees.
        val existing = child
        if (existing != null && existing.isAlive) {
            store.log(
                "supervisor",
                "spawn refused: previous child still alive, killing it first",
            )
            existing.destroyForcibly()
            child = null
            handleChildExit(gen, proc = null, exitCode = -1, spawnFailure = true)
            return
        }
        child = null

        // Fail-closed preflight, re-run on every spawn (initial and
        // backoff restart): a rootfs swapped/removed or bootstrap
        // marker lost since the last run refuses here instead of
        // spawning into a broken guest or a placeholder.
        val layout = PackLayout(filesDir)
        val resolution = try {
            ChildResolver.resolveDaemon(
                layout, File(applicationInfo.nativeLibraryDir),
            )
        } catch (e: Exception) {
            // Preflight itself must never wedge STARTING.
            ChildResolution.Refused(
                "daemon refused: preflight failed " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
        val spec = when (resolution) {
            is ChildResolution.Refused -> {
                update {
                    it.copy(
                        childKind = ChildKind.NONE,
                        childPid = -1,
                        detail = resolution.reason,
                    )
                }
                store.log("supervisor", resolution.reason)
                // Terminal for this run, not a backoff loop: the
                // missing piece needs an owner action (install /
                // bootstrap), and desired intent stays set per the
                // Slice 2 contract so boot/explicit start retries
                // after it is fixed. Locks release via FAILED.
                transition(SupervisorState.FAILED, resolution.reason)
                shutdownService()
                return
            }
            is ChildResolution.Ready -> resolution.spec
        }

        val proc = try {
            ProcessBuilder(spec.argv)
                .directory(filesDir)
                .redirectErrorStream(true)
                .apply { environment().putAll(spec.env) }
                .start()
        } catch (e: Exception) {
            store.log(
                "supervisor",
                "spawn failed kind=${spec.kind} ${e.javaClass.simpleName}: ${e.message}",
            )
            handleChildExit(gen, proc = null, exitCode = -1, spawnFailure = true)
            return
        }
        child = proc
        // Ownership handshake: anything that throws after the fork
        // (durable-state IO, illegal transition, thread start)
        // destroys the just-spawned child before the failure path
        // can schedule a respawn. A log/state write failure must
        // never leak a second daemon tree.
        var owned = false
        try {
            if (destroyed) {
                // Forked while onDestroy ran (see [child]): kill
                // the just-spawned child, schedule nothing.
                store.log(
                    "supervisor",
                    "service destroyed during spawn, killing child",
                )
                proc.destroyForcibly()
                child = null
                return
            }
            childStartedAtMs = System.currentTimeMillis()
            spawnsThisSession++
            val pid = pidOf(proc)
            update {
                it.copy(
                    childKind = spec.kind,
                    childPid = pid,
                    restartCount = it.restartCount +
                        if (spawnsThisSession > 1) 1 else 0,
                    detail = "spawned ${spec.kind} daemon in Ubuntu rootfs",
                )
            }
            store.log(
                "supervisor",
                "child spawned kind=${spec.kind} pid=$pid argv0=${spec.argv.first()} " +
                    "rootfs=${layout.rootfs.absolutePath}",
            )
            check(transition(SupervisorState.RUNNING, "child pid=$pid")) {
                "illegal transition to RUNNING from ${snapshot.state}"
            }
            drainChild(proc)
            thread(name = "tanto-child-wait", isDaemon = true) {
                val code = try {
                    proc.waitFor()
                } catch (_: InterruptedException) {
                    -1
                }
                try {
                    executor.execute {
                        handleChildExit(gen, proc, code)
                    }
                } catch (_: Exception) {
                    // Service destroyed while child exited; onDestroy
                    // already destroyed the child and released locks.
                }
            }
            owned = true
        } catch (e: Exception) {
            store.log(
                "supervisor",
                "post-spawn failure, destroying child " +
                    "${e.javaClass.simpleName}: ${e.message}",
            )
            if (!owned) {
                try {
                    proc.destroyForcibly()
                } catch (_: Exception) {
                    // Already dead; failure path still runs.
                }
            }
            handleChildExit(gen, proc, exitCode = -1, spawnFailure = true)
        }
    }

    private fun handleChildExit(
        gen: Long,
        proc: Process?,
        exitCode: Int,
        spawnFailure: Boolean = false,
    ) {
        if (destroyed) {
            // Queued before onDestroy shut the executor down:
            // scheduling a backoff now would throw or resurrect
            // supervision behind a dead service.
            store.log("supervisor", "child exit after destroy ignored")
            return
        }
        // Identity, not generation: the exit stop is waiting for
        // carries the spawn-time generation that stop itself bumped,
        // and dropping it as stale wedged STOPPING forever. An exit
        // for a process we no longer own is the only stale kind.
        if (proc != null && proc !== child) {
            store.log("supervisor", "stale child exit ignored (not current child)")
            return
        }
        if (proc == null && gen != generation) {
            store.log("supervisor", "stale spawn failure ignored gen=$gen current=$generation")
            return
        }
        val now = System.currentTimeMillis()
        val stopping = snapshot.state == SupervisorState.STOPPING
        val stable = !spawnFailure &&
            SupervisorPolicy.isStableRun(childStartedAtMs, now)
        // Defense in depth: never null a live child reference
        // without destroying it first.
        if (child?.isAlive == true) {
            store.log("supervisor", "destroying live child on exit path")
            child?.destroyForcibly()
        }
        child = null
        val failures = when {
            // An expected stop exit is not a failure.
            stopping || !snapshot.desiredRunning ->
                snapshot.consecutiveFailures
            stable -> 1
            else -> snapshot.consecutiveFailures + 1
        }
        update {
            it.copy(
                childPid = -1,
                consecutiveFailures = failures,
                lastExitCode = exitCode,
                lastExitAtMs = now,
                detail = if (spawnFailure) "spawn failure" else "child exit $exitCode",
            )
        }
        store.log(
            "supervisor",
            "child exit code=$exitCode spawnFailure=$spawnFailure stable=$stable " +
                "failures=$failures desired=${snapshot.desiredRunning} state=${snapshot.state}",
        )
        when (
            SupervisorPolicy.onChildExit(
                desiredRunning = snapshot.desiredRunning,
                stopping = stopping,
                consecutiveFailuresAfterThisExit = failures,
            )
        ) {
            SupervisorPolicy.ExitAction.STAY_STOPPED -> finalizeStop()
            SupervisorPolicy.ExitAction.TERMINAL_FAILURE -> {
                // Terminal: locks released by transition, service
                // stops, desiredRunning deliberately left set so a
                // later boot / explicit start retries with fresh budget.
                transition(
                    SupervisorState.FAILED,
                    "terminal: $failures consecutive failures",
                )
                store.log(
                    "supervisor",
                    "terminal failure, locks released, desired left set for retry",
                )
                shutdownService()
            }
            SupervisorPolicy.ExitAction.RESTART_AFTER_BACKOFF -> {
                val delay = SupervisorPolicy.backoffMs(failures - 1)
                transition(SupervisorState.BACKOFF, "restart in ${delay}ms")
                store.log("supervisor", "backoff ${delay}ms before restart")
                backoffFuture = executor.schedule({
                    if (gen == generation &&
                        snapshot.desiredRunning &&
                        snapshot.state == SupervisorState.BACKOFF &&
                        transition(SupervisorState.STARTING, "backoff elapsed")
                    ) {
                        spawnChild()
                    }
                }, delay, TimeUnit.MILLISECONDS)
            }
        }
    }

    private fun drainChild(proc: Process) {
        thread(name = "tanto-child-drain", isDaemon = true) {
            // Child output is untrusted: bounded line allocation,
            // stateful redaction, and a rate limit so a flooding
            // child cannot OOM the supervisor, evict its own
            // evidence trail, or force unbounded fsyncs. Drops
            // are counted and reported, never silent.
            val sanitizer = ChildLogSanitizer()
            val limiter = ChildLogRateLimiter()
            try {
                // Stale check by process identity (PR #6), not
                // generation: stop bumps generation while this
                // child is still the owned one, and its final
                // lines (and the drop report) must not be lost.
                BoundedChildLines.read(proc.inputStream) { raw, truncated ->
                    val line = sanitizer.sanitize(raw, truncated)
                    if (line != null && proc === child) {
                        // Monotonic clock: a wall-clock correction
                        // must not hold a full rate-limit window
                        // open and suppress child logs.
                        val decision = limiter.tryEmit(
                            SystemClock.elapsedRealtime(),
                        )
                        if (decision.droppedToReport > 0) {
                            store.log(
                                "child",
                                "log rate limit: dropped " +
                                    "${decision.droppedToReport} lines",
                            )
                        }
                        if (decision.emit) store.log("child", line)
                    }
                }
                val dropped = limiter.drainDropped()
                if (dropped > 0 && proc === child) {
                    store.log(
                        "child",
                        "log rate limit: dropped $dropped lines",
                    )
                }
            } catch (_: Exception) {
                // Stream closes when the child dies; exit path logs it.
            }
        }
    }

    // ---- helpers (executor thread unless noted) ----

    private fun transition(to: SupervisorState, why: String): Boolean {
        val from = snapshot.state
        if (!SupervisorPolicy.canTransition(from, to)) {
            store.log("supervisor", "illegal transition refused $from -> $to ($why)")
            return false
        }
        update { it.copy(state = to, detail = why) }
        store.log("supervisor", "state $from -> $to ($why) ${snapshot.statusLine()}")
        syncLocks()
        refreshNotification()
        return true
    }

    private fun update(mutator: (SupervisorSnapshot) -> SupervisorSnapshot) {
        snapshot = mutator(snapshot).copy(updatedAtMs = System.currentTimeMillis())
        store.save(snapshot)
    }

    private fun shutdownService() {
        releaseLocks()
        if (foreground) {
            stopForeground(STOP_FOREGROUND_REMOVE)
            foreground = false
        }
        stopSelf()
    }

    private fun syncLocks() {
        if (SupervisorPolicy.locksHeld(snapshot.state)) acquireLocks()
        else releaseLocks()
    }

    private fun acquireLocks() {
        if (wakeLock == null) {
            val pm = getSystemService(PowerManager::class.java)
            wakeLock = pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "tanto:supervisor",
            ).apply { setReferenceCounted(false) }
        }
        if (wifiLock == null) {
            val wm = applicationContext.getSystemService(WifiManager::class.java)
            wifiLock = wm.createWifiLock(
                WifiManager.WIFI_MODE_FULL_LOW_LATENCY, "tanto:supervisor",
            ).apply { setReferenceCounted(false) }
        }
        if (wakeLock?.isHeld != true) wakeLock?.acquire()
        if (wifiLock?.isHeld != true) wifiLock?.acquire()
    }

    private fun releaseLocks() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Exception) { /* already released */ }
        try {
            if (wifiLock?.isHeld == true) wifiLock?.release()
        } catch (_: Exception) { /* already released */ }
    }

    private fun ensureForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(
                CHANNEL, "Tanto supervisor", NotificationManager.IMPORTANCE_LOW,
            )
        )
        val notif = buildNotification()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notif)
        }
        foreground = true
    }

    private fun refreshNotification() {
        if (!foreground) return
        getSystemService(NotificationManager::class.java)
            .notify(NOTIF_ID, buildNotification())
    }

    private fun buildNotification(): Notification {
        val stopIntent = PendingIntent.getService(
            this, 0,
            Intent(this, SupervisorService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        val openIntent = PendingIntent.getActivity(
            this, 1,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Tanto supervisor")
            .setContentText(snapshot.statusLine())
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(
                Notification.Action.Builder(null, "Stop", stopIntent).build()
            )
            .build()
    }

    // Why did the previous process die? ApplicationExitInfo (API 30+)
    // distinguishes user stop, low memory, crash, ANR, etc. Logged
    // once per exit (timestamp watermark persisted in the snapshot).
    private fun captureExitReason() {
        if (Build.VERSION.SDK_INT < 30) return
        try {
            val am = getSystemService(ActivityManager::class.java)
            val reasons = am.getHistoricalProcessExitReasons(packageName, 0, 5)
            val latest = reasons.maxByOrNull { it.timestamp } ?: return
            if (latest.timestamp <= snapshot.lastExitInfoTsMs) return
            val reasonName = when (latest.reason) {
                ApplicationExitInfo.REASON_USER_REQUESTED -> "USER_REQUESTED"
                ApplicationExitInfo.REASON_USER_STOPPED -> "USER_STOPPED"
                ApplicationExitInfo.REASON_LOW_MEMORY -> "LOW_MEMORY"
                ApplicationExitInfo.REASON_CRASH -> "CRASH"
                ApplicationExitInfo.REASON_CRASH_NATIVE -> "CRASH_NATIVE"
                ApplicationExitInfo.REASON_ANR -> "ANR"
                ApplicationExitInfo.REASON_SIGNALED -> "SIGNALED"
                ApplicationExitInfo.REASON_EXIT_SELF -> "EXIT_SELF"
                ApplicationExitInfo.REASON_OTHER -> "OTHER"
                else -> "reason-${latest.reason}"
            }
            store.log(
                "supervisor",
                "previous process exit reason=$reasonName status=${latest.status} " +
                    "at=${latest.timestamp} desc=${latest.description ?: ""}",
            )
            snapshot = snapshot.copy(lastExitInfoTsMs = latest.timestamp)
            store.save(snapshot)
        } catch (e: Exception) {
            store.log("supervisor", "exit-reason capture failed ${e.javaClass.simpleName}")
        }
    }

    private fun pidOf(proc: Process): Long = try {
        // Process.pid() is API 26+ on Android but not in every stub
        // set; reflection keeps this compiling everywhere, -1 if absent.
        Process::class.java.getMethod("pid").invoke(proc) as Long
    } catch (_: Exception) {
        -1
    }

    companion object {
        const val ACTION_START = "app.tanto.spike.SUPERVISOR_START"
        const val ACTION_STOP = "app.tanto.spike.SUPERVISOR_STOP"
        const val ACTION_RESUME = "app.tanto.spike.SUPERVISOR_RESUME"
        const val EXTRA_SOURCE = "source"
        private const val CHANNEL = "supervisor"
        private const val NOTIF_ID = 2

        fun start(ctx: Context) {
            ctx.startForegroundService(
                Intent(ctx, SupervisorService::class.java).setAction(ACTION_START)
            )
        }

        fun stop(ctx: Context) {
            ctx.startService(
                Intent(ctx, SupervisorService::class.java).setAction(ACTION_STOP)
            )
        }

        fun resume(ctx: Context, source: String) {
            ctx.startForegroundService(
                Intent(ctx, SupervisorService::class.java)
                    .setAction(ACTION_RESUME)
                    .putExtra(EXTRA_SOURCE, source)
            )
        }
    }
}
