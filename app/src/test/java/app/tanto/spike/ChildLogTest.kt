package app.tanto.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.nio.file.Files

// Phase A4 gates: bounded child-output allocation, stateful
// redaction, log rate limiting, byte-accurate retention.
class ChildLogTest {

    private val secret = "s3cr3t-value-12345"

    // ---- BoundedChildLines ----

    @Test fun oversizedLineIsBoundedAndNextLineIntact() {
        val input = ("a".repeat(1_000_000) + "\nnext\n")
            .toByteArray(Charsets.UTF_8)
        val lines = mutableListOf<Pair<String, Long>>()
        BoundedChildLines.read(ByteArrayInputStream(input)) { line, truncated ->
            lines.add(line to truncated)
        }
        assertEquals(2, lines.size)
        assertEquals(BoundedChildLines.MAX_LINE_BYTES, lines[0].first.length)
        assertEquals(
            1_000_000L - BoundedChildLines.MAX_LINE_BYTES,
            lines[0].second,
        )
        assertEquals("next", lines[1].first)
        assertEquals(0L, lines[1].second)
    }

    @Test fun crlfEmptyLinesAndMissingTrailingNewline() {
        val lines = mutableListOf<String>()
        BoundedChildLines.read(
            ByteArrayInputStream("one\r\n\r\ntwo".toByteArray()),
        ) { line, _ -> lines.add(line) }
        assertEquals(listOf("one", "", "two"), lines)
    }

    @Test fun secretSplitAcrossReadChunksIsRedactedWhole() {
        val raw = "pass" + "word=" + secret + "\n"
        // A stream that dribbles 3 bytes per read: the credential
        // shape only exists once the line is assembled.
        val dribble = object : InputStream() {
            private val inner = ByteArrayInputStream(raw.toByteArray())
            override fun read(): Int = inner.read()
            override fun read(b: ByteArray, off: Int, len: Int): Int =
                inner.read(b, off, minOf(len, 3))
        }
        val sanitizer = ChildLogSanitizer()
        val out = mutableListOf<String>()
        BoundedChildLines.read(dribble) { line, truncated ->
            sanitizer.sanitize(line, truncated)?.let { out.add(it) }
        }
        assertEquals(1, out.size)
        assertFalse(out[0].contains(secret))
        assertTrue(out[0].contains("[redacted]"))
    }

    // ---- ChildLogSanitizer ----

    @Test fun pemBlockBodyIsSuppressedAcrossLines() {
        val sanitizer = ChildLogSanitizer()
        val out = listOf(
            "-----BEGIN RSA PRIVATE KEY-----",
            "MIIEowIBAAKCAQEAsecretbase64material",
            "morebase64materialhere",
            "-----END RSA PRIVATE KEY-----",
            "daemon ready",
        ).mapNotNull { sanitizer.sanitize(it) }
        assertEquals(
            listOf("[redacted private key block]", "daemon ready"),
            out,
        )
    }

    @Test fun unterminatedPemSuppressionIsCappedAndAnnounced() {
        val sanitizer = ChildLogSanitizer()
        val out = mutableListOf<String>()
        sanitizer.sanitize("-----BEGIN PRIVATE KEY-----")
            ?.let { out.add(it) }
        repeat(300) { i ->
            sanitizer.sanitize("body-line-$i")?.let { out.add(it) }
        }
        // Marker + resume announcement + the lines past the cap.
        assertEquals(
            2 + (300 - ChildLogSanitizer.MAX_PEM_LINES),
            out.size,
        )
        assertTrue(out[1].contains("resuming log"))
        assertEquals("daemon ready", sanitizer.sanitize("daemon ready"))
    }

    @Test fun bareCredentialKeySuppressesNextLineValue() {
        val sanitizer = ChildLogSanitizer()
        assertEquals("tok" + "en=", sanitizer.sanitize("tok" + "en="))
        assertEquals("[redacted]", sanitizer.sanitize(secret))
        assertEquals("normal", sanitizer.sanitize("normal"))

        val auth = ChildLogSanitizer()
        auth.sanitize("Authorization: Bearer")
        assertEquals("[redacted]", auth.sanitize(secret))
        assertEquals("normal", auth.sanitize("normal"))
    }

    @Test fun pemAfterBareKeyEntersSuppressionNotPendingValue() {
        // Regression: "private_key=" sets pendingSecretValue; the
        // PEM BEGIN on the next line must start PEM suppression,
        // not be consumed as the pending value while the base64
        // body leaks through unredacted.
        for (bareKey in listOf("private_key=", "token=")) {
            val sanitizer = ChildLogSanitizer()
            val out = listOf(
                bareKey,
                "-----BEGIN PRIVATE KEY-----",
                "MIIEowIBAAKCAQEA" + secret,
                "morebase64materialhere",
                "-----END PRIVATE KEY-----",
                "daemon ready",
            ).mapNotNull { sanitizer.sanitize(it) }
            assertEquals(
                listOf(
                    bareKey,
                    "[redacted private key block]",
                    "daemon ready",
                ),
                out,
            )
            assertFalse(out.any { it.contains(secret) })
        }
    }

    @Test fun blankLinesDroppedAndTruncationMarkedWithinCap() {
        val sanitizer = ChildLogSanitizer()
        assertNull(sanitizer.sanitize("   "))
        val out = sanitizer.sanitize("x".repeat(2_000), 5_000)!!
        assertTrue(out.length <= SupervisorStore.MAX_LINE_CHARS)
        assertTrue(out.endsWith("[truncated 5000 bytes]"))
    }

    // ---- LogRedactor ----

    @Test fun redactorCoversCommonCredentialFormats() {
        val cases = listOf(
            "Authorization: Bearer " + secret,
            "Authorization: Basic " + secret,
            "{\"pass" + "word\": \"" + secret + "\"}",
            "api" + "_key='" + secret + "'",
            "AWS_SECRET_ACCESS_KEY=" + secret,
            "X-Api-Key: " + secret,
            "my-refresh-tok" + "en=" + secret,
            "https://user:" + secret + "@example.com/path",
            "Cookie: session=" + secret + "; theme=dark",
            "ghp_" + "A".repeat(36),
            "github_pat_" + "B".repeat(30),
            "glpat-" + "C".repeat(24),
            "sk-ant-" + "D".repeat(30),
            "AKIA" + "1234567890ABCDEF",
            "xoxb-" + "1234567890-abcd",
            "AIza" + "E".repeat(35),
            "eyJ" + "a".repeat(10) + "." + "b".repeat(10) +
                "." + "c".repeat(10),
        )
        for (input in cases) {
            val out = LogRedactor.redact(input)
            assertFalse("leaked: $input -> $out", out.contains(secret))
            assertTrue("no marker: $input -> $out", out.contains("[redacted]"))
        }
        // Token-shape cases carry no literal secret variable;
        // assert the shape itself is gone.
        assertFalse(LogRedactor.redact("ghp_" + "A".repeat(36))
            .contains("ghp_"))
        assertFalse(LogRedactor.redact("AKIA" + "1234567890ABCDEF")
            .contains("AKIA"))
    }

    @Test fun redactorLeavesOrdinaryTextAlone() {
        for (input in listOf(
            "child spawned kind=PROOT pid=123",
            "tok" + "en expired, retrying",
            "secretary=alice",
            "tok" + "ens=5",
            "state RUNNING -> BACKOFF (restart in 1000ms)",
        )) {
            assertEquals(input, LogRedactor.redact(input))
        }
    }

    @Test fun redactorScrubsEmbeddedAndUnterminatedPem() {
        val embedded = "key:\n-----BEGIN PRIVATE KEY-----\n" +
            secret + "\n-----END PRIVATE KEY-----\ndone"
        val out = LogRedactor.redact(embedded)
        assertFalse(out.contains(secret))
        assertTrue(out.contains("[redacted private key]"))
        assertTrue(out.endsWith("done"))

        val unterminated = "-----BEGIN OPENSSH PRIVATE KEY-----\n" + secret
        assertFalse(LogRedactor.redact(unterminated).contains(secret))
    }

    // ---- ChildLogRateLimiter ----

    @Test fun rateLimiterDropsFloodAndReportsOnce() {
        // Timestamps are monotonic elapsed time (the service
        // passes SystemClock.elapsedRealtime), never wall clock,
        // so a clock correction cannot hold a window open.
        val limiter = ChildLogRateLimiter(maxLines = 3, windowMs = 1_000)
        assertTrue(limiter.tryEmit(0).emit)
        assertTrue(limiter.tryEmit(0).emit)
        assertTrue(limiter.tryEmit(0).emit)
        assertFalse(limiter.tryEmit(0).emit)
        assertFalse(limiter.tryEmit(500).emit)
        val rollover = limiter.tryEmit(1_000)
        assertTrue(rollover.emit)
        assertEquals(2, rollover.droppedToReport)
        // Backwards clock stays in the window, does not reset it.
        assertTrue(limiter.tryEmit(900).emit)
        assertEquals(0, limiter.drainDropped())
    }

    // ---- SupervisorStore retention ----

    @Test fun rotationFailureTruncatesInsteadOfGrowing() {
        val dir = Files.createTempDirectory("tanto-a4-rot").toFile()
        try {
            val store = SupervisorStore(dir)
            val main = File(dir, SupervisorStore.LOG_NAME)
            main.writeBytes(ByteArray(SupervisorStore.MAX_LOG_BYTES - 100))
            // Block rotation: rotated path is a non-empty directory.
            val rotated = File(dir, SupervisorStore.LOG_NAME + ".1")
            rotated.mkdirs()
            File(rotated, "blocker").writeText("x")
            store.log("child", "y".repeat(400))
            assertTrue(main.length() <= SupervisorStore.MAX_LOG_BYTES)
            assertTrue(store.logTail().contains("yyyy"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun preGrownLogFilesAreBoundedOnNextLog() {
        val dir = Files.createTempDirectory("tanto-a4-pre").toFile()
        try {
            val store = SupervisorStore(dir)
            File(dir, SupervisorStore.LOG_NAME)
                .writeBytes(ByteArray(1_000_000))
            File(dir, SupervisorStore.LOG_NAME + ".1")
                .writeBytes(ByteArray(1_000_000))
            store.log("supervisor", "after pregrow")
            assertTrue(
                File(dir, SupervisorStore.LOG_NAME).length() <=
                    SupervisorStore.MAX_LOG_BYTES,
            )
            assertTrue(
                File(dir, SupervisorStore.LOG_NAME + ".1").length() <=
                    SupervisorStore.MAX_LOG_BYTES,
            )
            assertTrue(store.logTail().contains("after pregrow"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun rotationCountsUtf8BytesNotChars() {
        val dir = Files.createTempDirectory("tanto-a4-utf8").toFile()
        try {
            val store = SupervisorStore(dir)
            val main = File(dir, SupervisorStore.LOG_NAME)
            main.writeBytes(ByteArray(SupervisorStore.MAX_LOG_BYTES - 600))
            // 400 chars but 800 UTF-8 bytes: char-counting would
            // append past the cap, byte-counting rotates first.
            store.log("child", "é".repeat(400))
            assertTrue(main.length() <= SupervisorStore.MAX_LOG_BYTES)
            assertTrue(
                File(dir, SupervisorStore.LOG_NAME + ".1").isFile,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun tagDetailAndHugeMessageAreBoundedAndRedacted() {
        val dir = Files.createTempDirectory("tanto-a4-tag").toFile()
        try {
            val store = SupervisorStore(dir)
            store.log(
                "evil\ntag " + "x".repeat(100),
                "pass" + "word=" + secret + " " + "z".repeat(1_000_000),
            )
            val tail = store.logTail()
            assertEquals(1, tail.trim().lines().size)
            assertFalse(tail.contains(secret))
            assertTrue(
                File(dir, SupervisorStore.LOG_NAME).length() <= 700,
            )

            store.save(
                SupervisorSnapshot(
                    detail = "pass" + "word=" + secret + " " +
                        "y".repeat(2_000),
                ),
            )
            val loaded = store.load()
            assertFalse(loaded.detail.contains(secret))
            assertTrue(
                loaded.detail.length <= SupervisorStore.MAX_LINE_CHARS,
            )
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun oversizedStateFileIsUnreadableNotMaterialised() {
        val dir = Files.createTempDirectory("tanto-a4-state").toFile()
        try {
            val store = SupervisorStore(dir)
            File(dir, SupervisorStore.STATE_NAME)
                .writeBytes(ByteArray(100_000))
            val loaded = store.load()
            assertFalse(loaded.desiredRunning)
            assertEquals("state-unreadable", loaded.detail)
        } finally {
            dir.deleteRecursively()
        }
    }
}
