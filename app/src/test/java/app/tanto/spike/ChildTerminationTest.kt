package app.tanto.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

// Phase A2 residual gates: a stop must never finalize clean over
// a live child, must stay bounded, and must fail honestly (not
// wedge, not fake IDLE) when the kill cannot be confirmed.
// Deterministic policy tests; parent-vs-tracee death on device
// remains a separate verification gate, not claimed here.
class ChildTerminationTest {

    private val clean = ChildTerminationPolicy.StopVerdict.FINALIZE_CLEAN
    private val recheck =
        ChildTerminationPolicy.StopVerdict.RECHECK_UNCONFIRMED
    private val fail = ChildTerminationPolicy.StopVerdict.FAIL_UNCONFIRMED

    @Test fun confirmedDeadChildFinalizesCleanAtAnyPoint() {
        assertEquals(clean, ChildTerminationPolicy.verdict(false, 0))
        assertEquals(
            clean,
            ChildTerminationPolicy.verdict(
                false, ChildTerminationPolicy.MAX_RECHECKS,
            ),
        )
        assertEquals(
            clean,
            ChildTerminationPolicy.verdict(
                false, ChildTerminationPolicy.MAX_RECHECKS + 100,
            ),
        )
    }

    @Test fun liveChildNeverFinalizesClean() {
        for (done in -1..ChildTerminationPolicy.MAX_RECHECKS + 100) {
            assertNotEquals(
                "alive child finalized clean at rechecksDone=$done",
                clean,
                ChildTerminationPolicy.verdict(true, done),
            )
        }
    }

    @Test fun liveChildRechecksUntilBoundThenFailsUnconfirmed() {
        assertEquals(recheck, ChildTerminationPolicy.verdict(true, 0))
        assertEquals(
            recheck,
            ChildTerminationPolicy.verdict(
                true, ChildTerminationPolicy.MAX_RECHECKS - 1,
            ),
        )
        assertEquals(
            fail,
            ChildTerminationPolicy.verdict(
                true, ChildTerminationPolicy.MAX_RECHECKS,
            ),
        )
        assertEquals(
            fail,
            ChildTerminationPolicy.verdict(
                true, ChildTerminationPolicy.MAX_RECHECKS + 1,
            ),
        )
    }

    @Test fun stopBoundIsFiniteAndComposedOfTheSchedule() {
        assertTrue(ChildTerminationPolicy.VERIFY_MARGIN_MS > 0)
        assertTrue(ChildTerminationPolicy.RECHECK_MS > 0)
        assertTrue(ChildTerminationPolicy.MAX_RECHECKS > 0)
        assertEquals(40_000L, ChildTerminationPolicy.totalBoundMs())
        assertEquals(
            1_000L + ChildTerminationPolicy.VERIFY_MARGIN_MS +
                ChildTerminationPolicy.MAX_RECHECKS *
                ChildTerminationPolicy.RECHECK_MS,
            ChildTerminationPolicy.totalBoundMs(graceMs = 1_000L),
        )
    }

    @Test fun unconfirmedStopCanLandInFailedNotRunning() {
        // The FAIL_UNCONFIRMED landing state must be reachable
        // from STOPPING, and STOPPING must still never jump
        // straight back to RUNNING over a possibly-live child.
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.STOPPING, SupervisorState.FAILED,
            )
        )
        assertTrue(
            SupervisorPolicy.canTransition(
                SupervisorState.STOPPING, SupervisorState.IDLE,
            )
        )
        assertFalse(
            SupervisorPolicy.canTransition(
                SupervisorState.STOPPING, SupervisorState.RUNNING,
            )
        )
        // FAILED holds no locks: an unconfirmed stop must not
        // drain the battery while it reports honestly.
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.FAILED))
        assertFalse(SupervisorPolicy.locksHeld(SupervisorState.STOPPING))
    }
}
