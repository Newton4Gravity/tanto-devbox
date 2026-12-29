package app.tanto.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

// Slice 2 gates, JVM side: backoff cap, terminal failure, lock policy,
// desired-state persistence, bounded durable log, child resolution.
// On-device survival gates are listed in docs/SLICE2_SUPERVISOR.md.
class SupervisorTest {

    @Test fun backoffDoublesAndCapsAt60s() {
        assertEquals(1_000L, SupervisorPolicy.backoffMs(0))
        assertEquals(2_000L, SupervisorPolicy.backoffMs(1))
        assertEquals(4_000L, SupervisorPolicy.backoffMs(2))
        assertEquals(32_000L, SupervisorPolicy.backoffMs(5))
        assertEquals(60_000L, SupervisorPolicy.backoffMs(6))
        assertEquals(60_000L, SupervisorPolicy.backoffMs(100))
        assertEquals(1_000L, SupervisorPolicy.backoffMs(-3))
    }

    @Test fun stableRunResetsBackoffLadder() {
        assertTrue(SupervisorPolicy.isStableRun(1_000, 61_000))
        assertFalse(SupervisorPolicy.isStableRun(1_000, 60_999))
        assertFalse(SupervisorPolicy.isStableRun(0, 999_999))
    }

    @Test fun locksOnlyWhileActivelySupervising() {
        assertTrue(SupervisorPolicy.locksHeld(SupervisorState.STARTING))
        assertTrue(SupervisorPolicy.locksHeld(SupervisorState.RUNNING))
        assertTrue(SupervisorPolicy.locksHeld(SupervisorState.BACKOFF))
        // Terminal / stopped states must hold nothing.
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.FAILED))
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.STOPPING))
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.IDLE))
    }

    @Test fun childExitDecisionMatrix() {
        val restart = SupervisorPolicy.ExitAction.RESTART_AFTER_BACKOFF
        val terminal = SupervisorPolicy.ExitAction.TERMINAL_FAILURE
        val stopped = SupervisorPolicy.ExitAction.STAY_STOPPED
        assertEquals(restart, SupervisorPolicy.onChildExit(true, false, 1))
        assertEquals(
            restart,
            SupervisorPolicy.onChildExit(
                true, false, SupervisorPolicy.MAX_CONSECUTIVE_FAILURES - 1,
            ),
        )
        assertEquals(
            terminal,
            SupervisorPolicy.onChildExit(
                true, false, SupervisorPolicy.MAX_CONSECUTIVE_FAILURES,
            ),
        )
        // Explicit stop / not desired always wins, even at the cap.
        assertEquals(stopped, SupervisorPolicy.onChildExit(false, false, 1))
        assertEquals(stopped, SupervisorPolicy.onChildExit(true, true, 1))
        assertEquals(
            stopped,
            SupervisorPolicy.onChildExit(
                true, true, SupervisorPolicy.MAX_CONSECUTIVE_FAILURES,
            ),
        )
    }

    @Test fun transitionsRefuseWedgedPaths() {
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.IDLE, SupervisorState.STARTING,
            )
        )
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.RUNNING, SupervisorState.BACKOFF,
            )
        )
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.BACKOFF, SupervisorState.FAILED,
            )
        )
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.FAILED, SupervisorState.STARTING,
            )
        )
        // No direct IDLE -> RUNNING: a child must be spawned first.
        assertFalse(
            SupervisorPolicy.canTransition(
                SupervisorState.IDLE, SupervisorState.RUNNING,
            )
        )
        assertFalse(
            SupervisorPolicy.canTransition(
                SupervisorState.STOPPING, SupervisorState.RUNNING,
            )
        )
    }

    @Test fun recoveryNeverResurrectsRunning() {
        assertEquals(
            SupervisorState.STARTING,
            SupervisorPolicy.recoveredState(
                SupervisorSnapshot(
                    desiredRunning = true, state = SupervisorState.RUNNING,
                )
            ),
        )
        assertEquals(
            SupervisorState.IDLE,
            SupervisorPolicy.recoveredState(
                SupervisorSnapshot(
                    desiredRunning = false, state = SupervisorState.RUNNING,
                )
            ),
        )
    }

    @Test fun desiredStateRoundTripsDurably() {
        val dir = Files.createTempDirectory("tanto-state").toFile()
        try {
            val store = SupervisorStore(dir)
            // Fresh install: not desired, IDLE.
            assertFalse(store.load().desiredRunning)
            assertEquals(SupervisorState.IDLE, store.load().state)

            val snap = SupervisorSnapshot(
                desiredRunning = true,
                state = SupervisorState.BACKOFF,
                childKind = ChildKind.PLACEHOLDER_SHELL,
                restartCount = 3,
                consecutiveFailures = 2,
                lastExitCode = 137,
                detail = "line1\nline2",
            )
            store.save(snap)
            val loaded = SupervisorStore(dir).load() // fresh instance = reboot
            assertTrue(loaded.desiredRunning)
            assertEquals(SupervisorState.BACKOFF, loaded.state)
            assertEquals(ChildKind.PLACEHOLDER_SHELL, loaded.childKind)
            assertEquals(3, loaded.restartCount)
            assertEquals(137, loaded.lastExitCode)
            assertEquals("line1 line2", loaded.detail)
            // Atomic save leaves no temp file behind.
            assertFalse(File(dir, "supervisor-state.txt.tmp").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun corruptStateDegradesToSafeDefault() {
        val dir = Files.createTempDirectory("tanto-corrupt").toFile()
        try {
            File(dir, SupervisorStore.STATE_NAME)
                .writeText("state=NOPE\ndesiredRunning=maybe\nrestartCount=x\n")
            val loaded = SupervisorStore(dir).load()
            assertFalse(loaded.desiredRunning)
            assertEquals(SupervisorState.IDLE, loaded.state)
            assertEquals(0, loaded.restartCount)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun logIsBoundedRedactedAndTailReadable() {
        val dir = Files.createTempDirectory("tanto-log").toFile()
        try {
            val store = SupervisorStore(dir)
            store.log("supervisor", "token=abc123 password: hunter2 Bearer xyz")
            val tail = store.logTail()
            assertFalse(tail.contains("abc123"))
            assertFalse(tail.contains("hunter2"))
            assertFalse(tail.contains("xyz"))
            assertTrue(tail.contains("[redacted]"))

            // Flood past the cap: rotation bounds total size.
            repeat(2_000) { store.log("child", "x".repeat(400)) }
            val main = File(dir, SupervisorStore.LOG_NAME)
            val rotated = File(dir, SupervisorStore.LOG_NAME + ".1")
            assertTrue(main.length() <= SupervisorStore.MAX_LOG_BYTES + 600)
            assertTrue(rotated.length() <= SupervisorStore.MAX_LOG_BYTES + 600)
            // Tail read is bounded and starts on a line boundary.
            val bounded = store.logTail(maxBytes = 1_024)
            assertTrue(bounded.length <= 1_024)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun childResolutionPrefersProotSlot() {
        val nativeDir = Files.createTempDirectory("tanto-native").toFile()
        val tmpDir = Files.createTempDirectory("tanto-tmp").toFile()
        try {
            // No PRoot bundled yet: placeholder shell, exec'd sleeper.
            val placeholder = ChildResolver.resolve(nativeDir, tmpDir)
            assertEquals(ChildKind.PLACEHOLDER_SHELL, placeholder.kind)
            assertEquals("/system/bin/sh", placeholder.argv.first())
            assertTrue(placeholder.argv.last().contains("exec /system/bin/sleep"))

            // PRoot slot present: it wins; loader env only when shipped.
            File(nativeDir, ChildResolver.PROOT_NAME).writeText("fake")
            val proot = ChildResolver.resolve(nativeDir, tmpDir)
            assertEquals(ChildKind.PROOT, proot.kind)
            assertTrue(proot.argv.first().endsWith(ChildResolver.PROOT_NAME))
            assertFalse(proot.env.containsKey("PROOT_LOADER"))
            assertEquals(tmpDir.absolutePath, proot.env["PROOT_TMP_DIR"])

            File(nativeDir, ChildResolver.PROOT_LOADER_NAME).writeText("fake")
            val withLoader = ChildResolver.resolve(nativeDir, tmpDir)
            assertTrue(
                withLoader.env["PROOT_LOADER"]!!
                    .endsWith(ChildResolver.PROOT_LOADER_NAME)
            )
        } finally {
            nativeDir.deleteRecursively()
            tmpDir.deleteRecursively()
        }
    }
}
