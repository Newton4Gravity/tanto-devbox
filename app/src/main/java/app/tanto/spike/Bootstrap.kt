package app.tanto.spike

import java.io.File
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

// Slice 3 — bootstrap child, deliberately NOT the daemon child.
//
// Operit2 lesson (android-apk-debug-builds skill §6): when bootstrap
// and daemon were the same child, a token update SIGTERMed it
// mid-apt, orphaning dpkg on the frontend lock. Here bootstrap is a
// short-lived PRoot child with its own argv (ProotArgv), run to
// completion before any daemon start is considered; the supervisor
// never signals it, and it never execs a daemon.
//
// The script is idempotent: every step is safe to re-run after a
// kill at any point. It creates every directory the daemon assumes,
// self-repairs dpkg state left by an interrupted package operation,
// and only then writes its done-marker (in guest /state, the
// dedicated guest-state dir outside the rootfs — never the
// host-only SupervisorStore dir — so a rootfs swap re-runs
// bootstrap against kept guest state).
// It installs nothing: package installation is a later slice, so a
// cold bootstrap is bounded and measurable on its own.

object BootstrapScript {
    // v2: dropped the hardcoded public DNS resolver (see below);
    // version bump re-runs bootstrap on existing installs.
    const val VERSION = 2
    const val GUEST_SCRIPT_PATH = "/root/.tanto-bootstrap.sh"
    const val MARKER_NAME = "bootstrap-v$VERSION.done"

    fun guestCommand(): List<String> = listOf("/bin/sh", GUEST_SCRIPT_PATH)

    /**
     * Pure script generation. [packId] is recorded in the marker so
     * a pack change is visible in state; it is validated to a safe
     * charset because it is interpolated into shell.
     */
    fun script(packId: String): String {
        require(packId.matches(Regex("[A-Za-z0-9._-]+"))) {
            "pack id not shell-safe: $packId"
        }
        return """
            |#!/bin/sh
            |# Tanto bootstrap v$VERSION for $packId — idempotent, installs nothing.
            |set -eu
            |export DEBIAN_FRONTEND=noninteractive
            |export TMPDIR=/tmp
            |# Every dir the daemon assumes, created before it can start.
            |mkdir -p /root/.cache /workspaces /state /tmp
            |mkdir -p /var/lib/dpkg /var/lib/apt/lists/partial /var/cache/apt/archives/partial
            |mkdir -p /run/lock /var/log
            |chmod 1777 /tmp || true
            |# DNS: deliberately NOT configured here. Bootstrap
            |# installs nothing and needs no network; hardcoding a
            |# public resolver would silently override the owner's
            |# network policy. Resolver choice (e.g. inheriting the
            |# Android link DNS) is an explicit owner-approved
            |# policy in a later slice, never a bootstrap default.
            |# /etc/resolv.conf is left exactly as the pack shipped.
            |if [ ! -s /etc/hosts ]; then
            |  printf '127.0.0.1 localhost\n' > /etc/hosts
            |fi
            |# dpkg self-repair preamble: finish any package operation a
            |# previous kill interrupted, before anything else uses apt.
            |# Lock wait is bounded; never kill -9 dpkg blindly.
            |dpkg --configure -a
            |apt-get check
            |# Marker last: its presence means every step above completed
            |# in this run. Written via rename so a kill cannot leave a
            |# torn marker that reads as done.
            |printf 'pack=$packId\nversion=$VERSION\n' > /state/$MARKER_NAME.tmp
            |mv /state/$MARKER_NAME.tmp /state/$MARKER_NAME
            |echo tanto-bootstrap-ok pack=$packId version=$VERSION
            |""".trimMargin()
    }

    /** True when [markerText] records a completed bootstrap for [packId]. */
    fun isDone(markerText: String?, packId: String): Boolean {
        if (markerText == null) return false
        val lines = markerText.lines().map { it.trim() }
        return "pack=$packId" in lines && "version=$VERSION" in lines
    }
}

data class BootstrapResult(
    val exitCode: Int?,
    val timedOut: Boolean,
    val outputTail: String,
    val elapsedMs: Long,
    /**
     * On timeout: true only when the PRoot parent was confirmed
     * dead after SIGKILL (its tracees then die via
     * PTRACE_O_EXITKILL; --kill-on-exit covers leader exit).
     * Null when no kill was needed. False = tree may still live;
     * callers must not start apt/dpkg work on that assumption.
     */
    val killConfirmed: Boolean? = null,
) {
    val ok: Boolean get() = !timedOut && exitCode == 0
    fun statusLine(): String =
        "bootstrap ok=$ok exit=${exitCode ?: "-"} timeout=$timedOut " +
            "killConfirmed=${killConfirmed ?: "-"} elapsedMs=$elapsedMs"
}

/**
 * Runs the bootstrap child to completion. Blocking: call off the
 * main thread. Refuses to run without an installed rootfs or the
 * pinned PRoot+loader, so a missing piece is a named failure, not
 * a half-bootstrapped guest.
 */
class BootstrapRunner(
    private val layout: PackLayout,
    private val nativeLibDir: File,
    private val manifest: PackManifest = UbuntuPackPin.MANIFEST,
) {
    fun isDone(): Boolean {
        val marker = File(layout.guestState, BootstrapScript.MARKER_NAME)
        return BootstrapScript.isDone(
            if (marker.isFile) marker.readText() else null, manifest.id,
        )
    }

    fun run(timeoutSeconds: Long = 600): BootstrapResult {
        val started = System.currentTimeMillis()
        layout.ensureHostDirs()
        val installer = UbuntuPackInstaller(layout, manifest)
        if (installer.status().installedId == null) {
            throw PackException("bootstrap refused: no installed rootfs")
        }
        val paths = ProotPaths.fromLayout(layout, nativeLibDir)
        if (!paths.proot.isFile) {
            throw PackException("bootstrap refused: PRoot missing at ${paths.proot.path}")
        }
        if (paths.loader == null) {
            throw PackException(
                "bootstrap refused: PRoot loader missing in ${nativeLibDir.path} " +
                    "(embedded-loader extraction is W^X-blocked)"
            )
        }

        // Script lives in home (bind-mounted /root, outside rootfs),
        // written atomically so a kill cannot leave a torn script.
        val scriptFile = File(layout.home, ".tanto-bootstrap.sh")
        val tmpScript = File(layout.home, ".tanto-bootstrap.sh.tmp")
        tmpScript.writeText(BootstrapScript.script(manifest.id))
        if (!tmpScript.renameTo(scriptFile)) {
            tmpScript.delete()
            throw PackException("bootstrap refused: cannot stage bootstrap script")
        }

        val command = ProotArgv.build(paths, BootstrapScript.guestCommand())
        val pb = ProcessBuilder(command.argv)
            .directory(layout.filesDir)
            .redirectErrorStream(true)
        pb.environment().putAll(command.env)
        val process = pb.start()

        // Drain concurrently with a bounded tail: readText() before
        // waitFor would block past the timeout on a hung child.
        // Bounded line allocation + redaction (Phase A4): the tail
        // is shown in the UI, so it gets the same treatment as
        // the durable child log. No rate limit here: bootstrap
        // output is bursty (apt) and only the tail is retained.
        val buf = StringBuilder()
        val sanitizer = ChildLogSanitizer()
        val drain = thread(isDaemon = true) {
            try {
                BoundedChildLines.read(process.inputStream) { raw, truncated ->
                    val line = sanitizer.sanitize(raw, truncated)
                    if (line != null) {
                        synchronized(buf) {
                            buf.append(line).append('\n')
                            if (buf.length > 8192) {
                                buf.delete(0, buf.length - 8192)
                            }
                        }
                    }
                }
            } catch (_: Exception) {
                // Stream closed on destroy; tail already captured.
            }
        }
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        var killConfirmed: Boolean? = null
        if (!finished) {
            // Process-tree kill, not just the parent: PRoot ignores
            // SIGTERM (its event loop handles only fatal signals and
            // ignores terminating ones), so destroy() would hang and
            // orphan the guest. SIGKILL the PRoot parent instead:
            // tracees carry PTRACE_O_EXITKILL, so the kernel kills
            // the whole guest tree when the tracer dies, and
            // --kill-on-exit (ProotArgv) covers the leader exiting
            // while children linger. Confirm parent death before
            // reporting; an unconfirmed kill is reported as such.
            process.destroyForcibly()
            killConfirmed = process.waitFor(10, TimeUnit.SECONDS)
        }
        drain.join(2_000)
        return BootstrapResult(
            exitCode = if (finished) process.exitValue() else null,
            timedOut = !finished,
            outputTail = synchronized(buf) { buf.toString() }.trim(),
            elapsedMs = System.currentTimeMillis() - started,
            killConfirmed = killConfirmed,
        )
    }
}
