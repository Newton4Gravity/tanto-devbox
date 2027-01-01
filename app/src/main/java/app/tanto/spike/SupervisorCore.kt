package app.tanto.spike

import java.io.File

// Slice 2 supervisor core, Slice 4 daemon child: pure policy + state
// machine. No Android imports, so every gate here is unit-tested on
// the JVM. The Android shell (SupervisorService / BootReceiver / UI)
// only executes the decisions made here; it never invents its own
// transitions.
//
// Production contract (docs/SLICE2_SUPERVISOR.md):
//  - desiredRunning is persisted intent, separate from observed state.
//    It survives process kill, swipe, reboot, and install-over; only an
//    explicit user stop clears it. Terminal failure does NOT clear it,
//    so boot / explicit start can retry a transient cause.
//  - Every path lands in a named state; there is no wedged state.
//  - Restart backoff doubles 1s -> 60s cap; a stable run resets it.
//  - Wake/wifi locks are held only while actively supervising.

enum class SupervisorState { IDLE, STARTING, RUNNING, BACKOFF, STOPPING, FAILED }

enum class ChildKind {
    PROOT,

    // Legacy persisted value from Slice 2. Never spawned since
    // Slice 4: a missing rootfs/bootstrap refuses instead of falling
    // back to a host placeholder that would fake a running daemon.
    PLACEHOLDER_SHELL,
    NONE,
}

data class SupervisorSnapshot(
    val desiredRunning: Boolean = false,
    val state: SupervisorState = SupervisorState.IDLE,
    val childKind: ChildKind = ChildKind.NONE,
    val childPid: Long = -1,
    val restartCount: Int = 0,
    val consecutiveFailures: Int = 0,
    val lastExitCode: Int? = null,
    val lastExitAtMs: Long = 0,
    val lastExitInfoTsMs: Long = 0,
    val updatedAtMs: Long = 0,
    val detail: String = "",
) {
    // Single-line status for UI / notification. Color is never the only
    // signal: state and desired intent are both spelled out.
    fun statusLine(): String {
        val base =
            "state=$state desired=${if (desiredRunning) "running" else "stopped"} " +
                "child=$childKind pid=$childPid restarts=$restartCount " +
                "failures=$consecutiveFailures lastExit=${lastExitCode ?: "-"}"
        // A terminal/refusal reason must be visible where the state
        // is, not only in the log tail.
        return if (state == SupervisorState.FAILED && detail.isNotBlank()) {
            "$base detail=$detail"
        } else {
            base
        }
    }
}

object SupervisorPolicy {
    const val BACKOFF_BASE_MS = 1_000L
    const val BACKOFF_CAP_MS = 60_000L
    // A child that stays up this long is a stable run: the next exit
    // restarts the backoff ladder from the base instead of escalating.
    const val STABLE_RUN_MS = 60_000L
    // Spawn/exit failures in a row before FAILED (terminal). Terminal
    // releases locks and stops the service; desiredRunning stays set.
    const val MAX_CONSECUTIVE_FAILURES = 10
    const val STOP_GRACE_MS = 5_000L

    // Stop finalization deadline after the grace kill: even if the
    // child-exit event is lost, STOPPING finalizes by this point
    // instead of wedging (the exit event accelerates, never gates).
    const val STOP_FINALIZE_MARGIN_MS = 5_000L

    // 1s, 2s, 4s, ... capped at 60s. attempt is 0-based consecutive
    // failures already seen; negative input clamps to the base.
    fun backoffMs(attempt: Int): Long {
        if (attempt <= 0) return BACKOFF_BASE_MS
        var delay = BACKOFF_BASE_MS
        repeat(attempt) {
            delay = minOf(BACKOFF_CAP_MS, delay * 2)
            if (delay == BACKOFF_CAP_MS) return BACKOFF_CAP_MS
        }
        return delay
    }

    fun isStableRun(startedAtMs: Long, exitedAtMs: Long): Boolean =
        startedAtMs > 0 && exitedAtMs - startedAtMs >= STABLE_RUN_MS

    // Locks follow observed supervision, never desired intent alone:
    // IDLE / STOPPING / FAILED must hold nothing, so a terminal or
    // stopped supervisor can never drain the battery holding locks.
    fun locksHeld(state: SupervisorState): Boolean = when (state) {
        SupervisorState.STARTING,
        SupervisorState.RUNNING,
        SupervisorState.BACKOFF -> true
        SupervisorState.IDLE,
        SupervisorState.STOPPING,
        SupervisorState.FAILED -> false
    }

    enum class ExitAction { RESTART_AFTER_BACKOFF, TERMINAL_FAILURE, STAY_STOPPED }

    // Decide what a child exit (or spawn failure) means. Explicit stop
    // always wins; desired intent drives restart; the failure cap is
    // the only terminal path.
    fun onChildExit(
        desiredRunning: Boolean,
        stopping: Boolean,
        consecutiveFailuresAfterThisExit: Int,
    ): ExitAction = when {
        stopping || !desiredRunning -> ExitAction.STAY_STOPPED
        consecutiveFailuresAfterThisExit >= MAX_CONSECUTIVE_FAILURES ->
            ExitAction.TERMINAL_FAILURE
        else -> ExitAction.RESTART_AFTER_BACKOFF
    }

    // Legal observed-state transitions. Anything else is a bug and is
    // refused (logged by the caller) rather than silently wedging.
    private val legal: Map<SupervisorState, Set<SupervisorState>> = mapOf(
        SupervisorState.IDLE to setOf(
            SupervisorState.STARTING, SupervisorState.IDLE,
        ),
        SupervisorState.STARTING to setOf(
            SupervisorState.RUNNING, SupervisorState.BACKOFF,
            SupervisorState.STOPPING, SupervisorState.FAILED,
            SupervisorState.IDLE,
        ),
        SupervisorState.RUNNING to setOf(
            SupervisorState.BACKOFF, SupervisorState.STOPPING,
            SupervisorState.FAILED, SupervisorState.STARTING,
            SupervisorState.IDLE,
        ),
        SupervisorState.BACKOFF to setOf(
            SupervisorState.STARTING, SupervisorState.STOPPING,
            SupervisorState.FAILED, SupervisorState.IDLE,
        ),
        SupervisorState.STOPPING to setOf(
            SupervisorState.IDLE, SupervisorState.STARTING,
            // Phase A2: stop bound exhausted with the child still
            // alive lands in FAILED (kill unconfirmed), never a
            // clean IDLE over a live child. See ChildTermination.
            SupervisorState.FAILED,
        ),
        SupervisorState.FAILED to setOf(
            SupervisorState.STARTING, SupervisorState.IDLE,
        ),
    )

    fun canTransition(from: SupervisorState, to: SupervisorState): Boolean =
        to in (legal[from] ?: emptySet())

    // Recovery after process death: whatever was persisted, a fresh
    // process with no child can only honestly claim IDLE (not desired)
    // or STARTING (desired, about to respawn). Never resurrect RUNNING
    // for a child this process does not own.
    fun recoveredState(persisted: SupervisorSnapshot): SupervisorState =
        if (persisted.desiredRunning) SupervisorState.STARTING
        else SupervisorState.IDLE

    // Full recovery reconciliation for a fresh process: observed
    // state is re-derived, and no child pid/kind is claimed for a
    // child this process does not own. Desired intent is preserved
    // exactly; only an explicit stop clears it.
    fun recoveredSnapshot(persisted: SupervisorSnapshot): SupervisorSnapshot =
        persisted.copy(
            state = recoveredState(persisted),
            childKind = ChildKind.NONE,
            childPid = -1,
            detail = "recovered desired=${persisted.desiredRunning} " +
                "persistedState=${persisted.state}",
        )

    enum class StartDecision {
        SPAWN, ALREADY_ACTIVE, DEFER_UNTIL_STOP, REFUSE_NOT_DESIRED,
    }

    // Explicit START is an intent writer; RESUME / boot / sticky are
    // nudges that may only ensure running iff already desired, so a
    // queued resume can never resurrect after an explicit stop.
    // [childActive] distinguishes a recovered STARTING (no child
    // owned yet, must spawn) from a live spawn already in flight.
    fun startDecision(
        explicit: Boolean,
        desiredRunning: Boolean,
        state: SupervisorState,
        childActive: Boolean,
    ): StartDecision = when {
        !explicit && !desiredRunning -> StartDecision.REFUSE_NOT_DESIRED
        state == SupervisorState.RUNNING ||
            state == SupervisorState.BACKOFF -> StartDecision.ALREADY_ACTIVE
        state == SupervisorState.STARTING && childActive ->
            StartDecision.ALREADY_ACTIVE
        state == SupervisorState.STOPPING -> StartDecision.DEFER_UNTIL_STOP
        else -> StartDecision.SPAWN
    }

    enum class StopDecision { FINALIZE_NOW, STOP_CHILD, ALREADY_STOPPING }

    fun stopDecision(
        state: SupervisorState,
        hasLiveChild: Boolean,
    ): StopDecision = when {
        state == SupervisorState.STOPPING -> StopDecision.ALREADY_STOPPING
        hasLiveChild -> StopDecision.STOP_CHILD
        else -> StopDecision.FINALIZE_NOW
    }

    enum class AfterStop { RESTART_DEFERRED_START, SHUTDOWN }

    // A start requested while STOPPING records desired intent; when
    // the stop finalizes, that deferred start runs instead of the
    // service shutting down and silently dropping it.
    fun afterStopFinalized(desiredRunning: Boolean): AfterStop =
        if (desiredRunning) AfterStop.RESTART_DEFERRED_START
        else AfterStop.SHUTDOWN
}

// What to spawn: the Slice 4 daemon child, and only that child.
// The supervised process is the pinned PRoot running a long-lived
// guest leader inside the installed Ubuntu rootfs, launched through
// ProotArgv so daemon and bootstrap share binds/env and the argv
// carries --kill-on-exit (leader exit SIGKILLs lingering tracees;
// SIGKILL of the PRoot parent kills tracees via PTRACE_O_EXITKILL).
// The guest shell execs sleep, so the guest leader IS the sleeper:
// one supervised tree (PRoot tracer + guest leader), no shell
// grandchild to orphan. A real daemon binary replaces the sleeper
// in a later slice without changing supervision.
//
// Fail-closed: any missing piece (PRoot, loader, rootfs, pack
// marker, pinned-pack match, guest binaries, bootstrap marker) is
// a named refusal. There is deliberately no placeholder fallback:
// a host shell reporting RUNNING while the Ubuntu daemon cannot
// start would be a phantom success.
data class ChildSpec(
    val kind: ChildKind,
    val argv: List<String>,
    val env: Map<String, String>,
)

sealed interface ChildResolution {
    data class Ready(val spec: ChildSpec) : ChildResolution
    data class Refused(val reason: String) : ChildResolution
}

object ChildResolver {
    const val PROOT_NAME = "libproot.so"
    const val PROOT_LOADER_NAME = "libproot-loader.so"

    // Absolute guest paths only (ProotArgv enforces). The ready
    // line is drained into the supervisor log as guest evidence;
    // it also identifies this daemon in an orphan's cmdline.
    val GUEST_COMMAND: List<String> = listOf(
        "/bin/sh", "-c",
        "echo tanto-daemon-ready; exec /usr/bin/sleep 86400",
    )

    fun resolveDaemon(
        layout: PackLayout,
        nativeLibDir: File,
        manifest: PackManifest = layout.manifest,
    ): ChildResolution {
        val paths = ProotPaths.fromLayout(layout, nativeLibDir)
        if (!paths.proot.isFile) {
            return refused(
                "PRoot missing at ${paths.proot.path} " +
                    "(pinned $PROOT_NAME not bundled)"
            )
        }
        if (paths.loader == null) {
            return refused(
                "PRoot loader missing in ${nativeLibDir.path} " +
                    "(embedded-loader extraction is W^X-blocked)"
            )
        }
        if (!layout.rootfs.isDirectory) {
            return refused(
                "Ubuntu rootfs not installed at ${layout.rootfs.path}; " +
                    "download+install the pinned pack first"
            )
        }
        val installedId = try {
            UbuntuPackInstaller(layout, manifest).status().installedId
        } catch (e: Exception) {
            return refused(
                "rootfs pack marker unreadable " +
                    "(${e.javaClass.simpleName}: ${e.message}); " +
                    "reinstall the pinned pack"
            )
        }
        if (installedId == null) {
            return refused(
                "rootfs pack marker missing/unreadable " +
                    "(${layout.rootfs.path}/${UbuntuPackInstaller.MARKER_NAME}); " +
                    "reinstall the pinned pack"
            )
        }
        if (installedId != manifest.id) {
            return refused(
                "installed pack $installedId != pinned ${manifest.id}; " +
                    "reinstall the pinned pack"
            )
        }
        // Guest leader binaries must exist in the rootfs itself;
        // bin/ is a symlink to usr/bin in Ubuntu Base, accept either.
        val guestSh = listOf("bin/sh", "usr/bin/sh")
            .any { File(layout.rootfs, it).exists() }
        val guestSleep = listOf("bin/sleep", "usr/bin/sleep")
            .any { File(layout.rootfs, it).exists() }
        if (!guestSh || !guestSleep) {
            return refused(
                "guest /bin/sh or /usr/bin/sleep missing in rootfs " +
                    "(sh=$guestSh sleep=$guestSleep); reinstall the pinned pack"
            )
        }
        val marker = File(layout.guestState, BootstrapScript.MARKER_NAME)
        val bootstrapDone = try {
            BootstrapScript.isDone(
                if (marker.isFile) marker.readText() else null, manifest.id,
            )
        } catch (e: Exception) {
            return refused(
                "bootstrap marker unreadable (${marker.path}: " +
                    "${e.javaClass.simpleName}: ${e.message}); " +
                    "run the bootstrap child first"
            )
        }
        if (!bootstrapDone) {
            return refused(
                "bootstrap marker missing/stale " +
                    "(${marker.path} for pack ${manifest.id}); " +
                    "run the bootstrap child first"
            )
        }
        try {
            layout.ensureHostDirs()
        } catch (e: Exception) {
            return refused(
                "cannot create host dirs under ${layout.filesDir.path}: " +
                    "${e.javaClass.simpleName}: ${e.message}"
            )
        }
        // No DNS is configured here or in ProotArgv: no resolver
        // bind, no nameserver env, /etc/resolv.conf stays exactly
        // as the pinned pack shipped it. INTERNET remains the
        // Slice 3 hash-scoped pack-download permission, unchanged.
        val command = try {
            ProotArgv.build(paths, GUEST_COMMAND)
        } catch (e: Exception) {
            return refused(
                "PRoot argv invalid: ${e.javaClass.simpleName}: ${e.message}"
            )
        }
        return ChildResolution.Ready(
            ChildSpec(
                kind = ChildKind.PROOT,
                argv = command.argv,
                env = command.env,
            )
        )
    }

    private fun refused(why: String): ChildResolution.Refused =
        ChildResolution.Refused("daemon refused: $why")
}

// Orphan identity after process death: a persisted pid alone proves
// nothing (pid reuse), so an orphan is only ours when its cmdline
// is exactly this daemon's PRoot invocation. The bootstrap child
// shares PRoot+rootfs but not the daemon guest command, so it can
// never match. Unreadable cmdline = not ours = never killed.
object DaemonOrphan {
    fun matchesDaemon(
        cmdline: String,
        prootPath: String,
        rootfsPath: String,
    ): Boolean {
        val tokens = cmdline.split('\u0000').filter { it.isNotEmpty() }
        return tokens.firstOrNull() == prootPath &&
            "-r" in tokens &&
            rootfsPath in tokens &&
            "--kill-on-exit" in tokens &&
            tokens.any { it.contains("tanto-daemon-ready") }
    }
}

// Log redaction: supervisor lines carry no secrets by construction, but
// drained child output is untrusted text. Scrub obvious credential
// shapes before anything reaches the durable log. This is a
// best-effort scrubber, not a guarantee: an unlabelled secret in a
// novel format will pass, so the real rules are to never log env
// values or secret-bearing argv in the first place (callers log
// argv0/kind/pid only) and to treat the log as sensitive anyway.
// Multi-line shapes (PEM blocks, bare key then value) are handled
// statefully by ChildLogSanitizer; a PEM block embedded in one
// message is also scrubbed here.
object LogRedactor {
    // Bound regex work on hostile input; anything past this is
    // truncated by the caller to MAX_LINE_CHARS regardless, and a
    // secret straddling that cap starts well inside this window.
    const val MAX_INPUT_CHARS = 8_192

    private val pemBlock = Regex(
        "(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----" +
            ".*?-----END [A-Z0-9 ]*PRIVATE KEY-----",
    )
    private val pemUnterminated = Regex(
        "(?is)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----.*",
    )
    private val urlUserinfo =
        Regex("(?i)\\b([a-z][a-z0-9+.-]{1,31}://)[^\\s/@:]+:[^\\s/@]+@")
    private val cookieHeader =
        Regex("(?i)\\b(set-cookie|cookie)(\\s*:\\s*).*")
    private val authScheme = Regex("(?i)\\b(bearer|basic)\\s+\\S+")
    private val knownTokens = listOf(
        Regex("\\bgh[pousr]_[A-Za-z0-9]{20,}\\b"),
        Regex("\\bgithub_pat_[A-Za-z0-9_]{20,}\\b"),
        Regex("\\bglpat-[A-Za-z0-9_\\-]{20,}\\b"),
        Regex("\\bsk-(?:ant-)?[A-Za-z0-9_\\-]{20,}\\b"),
        Regex("\\b(?:AKIA|ASIA)[0-9A-Z]{16}\\b"),
        Regex("\\bxox[baprs]-[A-Za-z0-9-]{10,}\\b"),
        Regex("\\bAIza[A-Za-z0-9_\\-]{35}\\b"),
        // JWT: header.payload.signature, base64url segments.
        Regex(
            "\\beyJ[A-Za-z0-9_\\-]{8,}\\.[A-Za-z0-9_\\-]{8,}" +
                "\\.[A-Za-z0-9_\\-]{8,}\\b",
        ),
    )
    // Env/header style compound names: AWS_SECRET_ACCESS_KEY=...,
    // X-Api-Key: ..., my-refresh-token=...
    private val compoundKeyValue = Regex(
        "(?i)\\b([a-z0-9]+(?:[_-][a-z0-9]+)*[_-]" +
            "(?:secret|token|password|passwd|api[_-]?key|" +
            "private[_-]?key|credentials?)" +
            "(?:[_-][a-z0-9]+)*)\\s*[:=]\\s*" +
            "(?:\"[^\"]*\"|'[^']*'|\\S+)",
    )
    // Bare keys, quoted or JSON style: token=..., "password": "..."
    private val keyValue = Regex(
        "(?i)[\"']?\\b(access[_-]?token|refresh[_-]?token|" +
            "id[_-]?token|api[_-]?key|client[_-]?secret|" +
            "private[_-]?key|password|passwd|pwd|secret|token|" +
            "authorization|credentials?|auth)[\"']?\\s*[:=]\\s*" +
            "(?:\"[^\"]*\"|'[^']*'|\\S+)",
    )

    fun redact(line: String): String {
        var out = line.take(MAX_INPUT_CHARS)
        out = pemBlock.replace(out, "[redacted private key]")
        out = pemUnterminated.replace(out, "[redacted private key]")
        out = urlUserinfo.replace(out) { "${it.groupValues[1]}[redacted]@" }
        for (pattern in knownTokens) {
            out = pattern.replace(out, "[redacted]")
        }
        out = cookieHeader.replace(out) {
            "${it.groupValues[1]}${it.groupValues[2]}[redacted]"
        }
        out = authScheme.replace(out) { "${it.groupValues[1]} [redacted]" }
        out = compoundKeyValue.replace(out) {
            "${it.groupValues[1]}=[redacted]"
        }
        out = keyValue.replace(out) { "${it.groupValues[1]}=[redacted]" }
        return out
    }
}
