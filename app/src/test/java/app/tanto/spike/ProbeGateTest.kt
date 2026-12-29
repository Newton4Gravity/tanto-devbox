package app.tanto.spike

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ProbeGateTest {
    @Test fun phantomPassRequiresAllAlive() {
        assertTrue(ProbeGate.phantomPass(20, 20, 20))
        assertFalse(ProbeGate.phantomPass(20, 19, 20))
        assertFalse(ProbeGate.phantomPass(0, 0, 0))
    }

    @Test fun batteryFailOverDoubleBaseline() {
        assertTrue(ProbeGate.batteryFail(2.1, 1.0))
        assertFalse(ProbeGate.batteryFail(2.0, 1.0))
        // Zero baseline is inconclusive = fail, never a pass.
        assertTrue(ProbeGate.batteryFail(5.0, 0.0))
        assertTrue(ProbeGate.batteryFail(0.0, 0.0))
    }
}
