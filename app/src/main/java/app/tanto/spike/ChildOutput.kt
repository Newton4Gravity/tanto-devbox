package app.tanto.spike

import java.io.ByteArrayOutputStream
import java.io.InputStream

// Phase A4: child output is untrusted input. The drain must never
// allocate in proportion to what the child emits, never fsync in
// proportion to its line rate, and never persist a credential shape
// just because it was split across lines. Pure JVM, unit-tested;
// SupervisorService / BootstrapRunner only wire streams to it.

// Bounded line splitter over a child stream. Unlike
// BufferedReader.forEachLine (which materialises a whole line of
// arbitrary length before any cap can apply), at most
// [maxLineBytes] of a line are retained; the rest is counted and
// discarded until the newline, so a child emitting one endless
// line costs O(maxLineBytes) memory and the next line is intact.
// Retained bytes are decoded as UTF-8 (a codepoint split by the
// cap decodes as U+FFFD). A final line without a newline is
// emitted; a trailing newline does not produce a phantom line.
object BoundedChildLines {
    // Retained well past SupervisorStore.MAX_LINE_CHARS so the
    // redactor sees a secret that straddles the persisted cap
    // whole, and can scrub it before truncation.
    const val MAX_LINE_BYTES = 4_096

    fun read(
        input: InputStream,
        maxLineBytes: Int = MAX_LINE_BYTES,
        onLine: (line: String, truncatedBytes: Long) -> Unit,
    ) {
        require(maxLineBytes > 0) { "maxLineBytes must be positive" }
        val chunk = ByteArray(8_192)
        val current = ByteArrayOutputStream(minOf(maxLineBytes, 8_192))
        var truncatedBytes = 0L

        fun emit() {
            var bytes = current.toByteArray()
            if (bytes.isNotEmpty() && bytes[bytes.size - 1] == '\r'.code.toByte()) {
                bytes = bytes.copyOf(bytes.size - 1)
            }
            onLine(String(bytes, Charsets.UTF_8), truncatedBytes)
            current.reset()
            truncatedBytes = 0
        }

        while (true) {
            val n = input.read(chunk)
            if (n < 0) break
            for (i in 0 until n) {
                val b = chunk[i]
                when {
                    b == '\n'.code.toByte() -> emit()
                    current.size() < maxLineBytes -> current.write(b.toInt())
                    else -> truncatedBytes++
                }
            }
        }
        if (current.size() > 0 || truncatedBytes > 0) emit()
    }
}

// Stateful per-stream sanitizer: LogRedactor handles single-line
// shapes; this layer handles secrets whose shape spans lines.
//  - A PEM private-key block is replaced by one marker line and
//    its base64 body suppressed until the END line. Suppression
//    is capped (MAX_PEM_LINES, far past any real key) so an
//    unterminated BEGIN cannot silence the log forever; resuming
//    is announced, and any key material past the cap is the
//    documented residual of that trade-off.
//  - A line ending in a bare credential key ("token=",
//    "Authorization: Bearer") suppresses the next non-blank
//    line, which is where the value would land.
//  - Blank lines are dropped (no fsync for child whitespace).
// Output is capped at SupervisorStore.MAX_LINE_CHARS with an
// explicit truncation marker when the reader discarded bytes.
class ChildLogSanitizer {
    private var inPrivateKey = false
    private var privateKeyLines = 0
    private var pendingSecretValue = false

    fun sanitize(raw: String, truncatedBytes: Long = 0): String? {
        val line = raw.trim()
        if (inPrivateKey) {
            privateKeyLines++
            if (PEM_END.containsMatchIn(line)) {
                inPrivateKey = false
                privateKeyLines = 0
                return null
            }
            if (privateKeyLines >= MAX_PEM_LINES) {
                inPrivateKey = false
                privateKeyLines = 0
                return "[redacted private key block: suppression cap " +
                    "reached, resuming log]"
            }
            return null
        }
        if (line.isEmpty()) return null
        // PEM detection before pending-secret consumption: a bare
        // "private_key=" followed by a PEM block must enter PEM
        // suppression, not consume only the BEGIN line as the
        // pending value and leak the base64 body that follows.
        if (PEM_BEGIN.containsMatchIn(line)) {
            pendingSecretValue = false
            if (PEM_END.containsMatchIn(line)) {
                return cap(LogRedactor.redact(line), truncatedBytes)
            }
            inPrivateKey = true
            privateKeyLines = 0
            return "[redacted private key block]"
        }
        if (pendingSecretValue) {
            pendingSecretValue = false
            return "[redacted]"
        }
        if (PENDING_SECRET_KEY.containsMatchIn(line)) {
            pendingSecretValue = true
        }
        return cap(LogRedactor.redact(line), truncatedBytes)
    }

    private fun cap(text: String, truncatedBytes: Long): String {
        val max = SupervisorStore.MAX_LINE_CHARS
        if (truncatedBytes <= 0) return text.take(max)
        val marker = " [truncated $truncatedBytes bytes]"
        return text.take(max - marker.length) + marker
    }

    companion object {
        const val MAX_PEM_LINES = 256
        private val PEM_BEGIN =
            Regex("(?i)-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")
        private val PEM_END =
            Regex("(?i)-----END [A-Z0-9 ]*PRIVATE KEY-----")
        private val PENDING_SECRET_KEY = Regex(
            "(?i)(?:\\b(?:access[_-]?token|refresh[_-]?token|" +
                "api[_-]?key|client[_-]?secret|private[_-]?key|" +
                "password|passwd|secret|token|authorization)" +
                "\\s*[:=]\\s*|\\b(?:bearer|basic)\\s*)$",
        )
    }
}

// Bounds durable-log writes from a flooding child: at most
// [maxLines] emitted per [windowMs] (each emit is an fsync in
// SupervisorStore), the rest counted and reported once when the
// window rolls over or the stream ends, so the loss is visible
// in the log instead of silent. Supervisor's own events do not
// go through this limiter and can never be starved by the child.
// Callers must pass a monotonic clock (SystemClock
// .elapsedRealtime on Android), never wall-clock time: a
// backwards clock correction would otherwise keep a full
// window open and drop child output until the clock catches up.
class ChildLogRateLimiter(
    private val maxLines: Int = MAX_LINES_PER_WINDOW,
    private val windowMs: Long = WINDOW_MS,
) {
    data class Decision(val emit: Boolean, val droppedToReport: Int)

    private var windowStartMs = -1L
    private var emittedInWindow = 0
    private var droppedInWindow = 0

    init {
        require(maxLines > 0) { "maxLines must be positive" }
        require(windowMs > 0) { "windowMs must be positive" }
    }

    @Synchronized
    fun tryEmit(monotonicNowMs: Long): Decision {
        // Monotonic time never runs backwards within a process;
        // if it somehow does, staying in the current window is
        // the fail-closed choice against a flooding child.
        if (windowStartMs < 0 ||
            monotonicNowMs - windowStartMs >= windowMs
        ) {
            val report = droppedInWindow
            windowStartMs = monotonicNowMs
            emittedInWindow = 1
            droppedInWindow = 0
            return Decision(emit = true, droppedToReport = report)
        }
        if (emittedInWindow < maxLines) {
            emittedInWindow++
            return Decision(emit = true, droppedToReport = 0)
        }
        droppedInWindow++
        return Decision(emit = false, droppedToReport = 0)
    }

    // Stream ended: surface any unreported drops exactly once.
    @Synchronized
    fun drainDropped(): Int {
        val report = droppedInWindow
        droppedInWindow = 0
        return report
    }

    companion object {
        const val MAX_LINES_PER_WINDOW = 100
        const val WINDOW_MS = 10_000L
    }
}
