package app.tanto.spike

import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile

// Durable supervisor state + log. Plain java.io under an injected
// directory (filesDir/state in production, a temp dir in unit tests),
// outside any future rootfs so a rootfs wipe can never take desired
// state with it. Zero dependencies; this is the only writer of both
// files. All entry points are synchronized: service executor, boot
// receiver, and UI reads can race, the files must not.
class SupervisorStore(private val dir: File) {

    private val stateFile = File(dir, STATE_NAME)
    private val logFile = File(dir, LOG_NAME)
    private val rotatedLogFile = File(dir, "$LOG_NAME.1")

    init {
        dir.mkdirs()
    }

    // ---- persisted snapshot ----

    @Synchronized
    fun load(): SupervisorSnapshot {
        if (!stateFile.isFile) return SupervisorSnapshot()
        // A bloated/corrupt state file must not be materialised
        // line by line on boot; treat it as unreadable (safe
        // default) rather than allocating without bound.
        if (stateFile.length() > MAX_STATE_BYTES) {
            return SupervisorSnapshot(detail = "state-unreadable")
        }
        val map = mutableMapOf<String, String>()
        try {
            stateFile.forEachLine { line ->
                val eq = line.indexOf('=')
                if (eq > 0) map[line.substring(0, eq)] = line.substring(eq + 1)
            }
        } catch (_: Exception) {
            // Unreadable state must not wedge boot: fall back to the
            // safe default (not desired) and let the caller log it.
            return SupervisorSnapshot(detail = "state-unreadable")
        }
        // Unknown enum values (downgrade / corruption) degrade to safe
        // defaults instead of crashing the supervisor on every start.
        return SupervisorSnapshot(
            desiredRunning = map["desiredRunning"] == "true",
            state = enumOr(map["state"], SupervisorState.IDLE),
            childKind = enumOr(map["childKind"], ChildKind.NONE),
            childPid = map["childPid"]?.toLongOrNull() ?: -1,
            restartCount = map["restartCount"]?.toIntOrNull() ?: 0,
            consecutiveFailures = map["consecutiveFailures"]?.toIntOrNull() ?: 0,
            lastExitCode = map["lastExitCode"]?.toIntOrNull(),
            lastExitAtMs = map["lastExitAtMs"]?.toLongOrNull() ?: 0,
            lastExitInfoTsMs = map["lastExitInfoTsMs"]?.toLongOrNull() ?: 0,
            updatedAtMs = map["updatedAtMs"]?.toLongOrNull() ?: 0,
            detail = map["detail"] ?: "",
        )
    }

    // Atomic: write temp, fsync, rename over. A kill mid-write leaves
    // either the old snapshot or the new one, never a torn file.
    @Synchronized
    fun save(snapshot: SupervisorSnapshot) {
        dir.mkdirs()
        val body = buildString {
            append("desiredRunning=").append(snapshot.desiredRunning).append('\n')
            append("state=").append(snapshot.state.name).append('\n')
            append("childKind=").append(snapshot.childKind.name).append('\n')
            append("childPid=").append(snapshot.childPid).append('\n')
            append("restartCount=").append(snapshot.restartCount).append('\n')
            append("consecutiveFailures=").append(snapshot.consecutiveFailures).append('\n')
            append("lastExitCode=").append(snapshot.lastExitCode ?: "").append('\n')
            append("lastExitAtMs=").append(snapshot.lastExitAtMs).append('\n')
            append("lastExitInfoTsMs=").append(snapshot.lastExitInfoTsMs).append('\n')
            append("updatedAtMs=").append(snapshot.updatedAtMs).append('\n')
            // detail is free text; keep it single-line, redacted,
            // and capped so the format stays parseable and bounded
            // no matter what a caller passes.
            append("detail=")
                .append(
                    LogRedactor.redact(snapshot.detail)
                        .replace('\n', ' ').replace('\r', ' ')
                        .take(MAX_LINE_CHARS),
                )
                .append('\n')
        }
        val tmp = File(dir, "$STATE_NAME.tmp")
        FileOutputStream(tmp).use { out ->
            out.write(body.toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
        if (!tmp.renameTo(stateFile)) {
            // Rename can fail across filesystems; same dir should not,
            // but never lose desired state silently: direct write.
            FileOutputStream(stateFile).use { out ->
                out.write(body.toByteArray(Charsets.UTF_8))
                out.flush()
                out.fd.sync()
            }
            tmp.delete()
        }
    }

    // ---- durable bounded log ----

    // Append one redacted, single-line, length-capped entry and fsync:
    // supervisor events are low-frequency, and the log is the evidence
    // trail after a kill/reboot, so durability beats throughput here.
    // Rotation keeps total on-disk log <= ~2x MAX_LOG_BYTES forever.
    @Synchronized
    fun log(tag: String, message: String, atMs: Long = System.currentTimeMillis()) {
        dir.mkdirs()
        // Tag is internal today; cap/sanitise anyway so no caller
        // can forge extra log lines or unbounded records via it.
        val cleanTag = tag.replace(WHITESPACE, " ").trim()
            .take(MAX_TAG_CHARS).ifEmpty { "log" }
        val clean = LogRedactor.redact(message)
            .replace('\n', ' ').replace('\r', ' ')
            .take(MAX_LINE_CHARS)
        val bytes = "$atMs $cleanTag $clean\n".toByteArray(Charsets.UTF_8)
        // Retention is byte-accurate (multibyte text counts its
        // UTF-8 bytes, not chars) and holds even if the files
        // were pre-grown past the cap by something else: an
        // oversized rotated file is dropped, an oversized main
        // file is truncated rather than renamed into retention,
        // and a failed rotation truncates instead of letting the
        // main file grow without bound.
        if (rotatedLogFile.isFile &&
            rotatedLogFile.length() > MAX_LOG_BYTES
        ) {
            truncate(rotatedLogFile)
        }
        if (logFile.isFile &&
            logFile.length() + bytes.size > MAX_LOG_BYTES
        ) {
            if (logFile.length() > MAX_LOG_BYTES) {
                truncate(logFile)
            } else {
                rotatedLogFile.delete()
                if (!logFile.renameTo(rotatedLogFile)) {
                    truncate(logFile)
                }
            }
        }
        FileOutputStream(logFile, true).use { out ->
            out.write(bytes)
            out.flush()
            out.fd.sync()
        }
    }

    private fun truncate(file: File) {
        try {
            FileOutputStream(file, false).use { it.fd.sync() }
        } catch (_: Exception) {
            // Best effort: the append below still proceeds, and
            // the next log call retries the bound.
        }
    }

    // Bounded tail read for UI: seeks to the last maxBytes instead of
    // loading an unbounded file on the UI thread.
    @Synchronized
    fun logTail(maxBytes: Int = 8_192): String {
        if (!logFile.isFile) return ""
        val cappedMaxBytes = maxBytes.coerceIn(0, MAX_LOG_BYTES)
        return try {
            RandomAccessFile(logFile, "r").use { raf ->
                val len = raf.length()
                val start = maxOf(0L, len - cappedMaxBytes)
                raf.seek(start)
                val buf = ByteArray((len - start).toInt())
                raf.readFully(buf)
                var text = String(buf, Charsets.UTF_8)
                if (start > 0) {
                    // Drop the partial first line.
                    val nl = text.indexOf('\n')
                    if (nl >= 0) text = text.substring(nl + 1)
                }
                text
            }
        } catch (_: Exception) {
            ""
        }
    }

    private inline fun <reified T : Enum<T>> enumOr(
        name: String?,
        fallback: T,
    ): T = enumValues<T>().firstOrNull { it.name == name } ?: fallback

    companion object {
        const val STATE_NAME = "supervisor-state.txt"
        const val LOG_NAME = "supervisor.log"
        const val MAX_LOG_BYTES = 256 * 1024
        const val MAX_LINE_CHARS = 500
        const val MAX_TAG_CHARS = 32
        const val MAX_STATE_BYTES = 64 * 1024
        private val WHITESPACE = Regex("\\s+")

        // Production location: filesDir/state, outside any rootfs.
        fun inFilesDir(filesDir: File): SupervisorStore =
            SupervisorStore(File(filesDir, "state"))
    }
}
