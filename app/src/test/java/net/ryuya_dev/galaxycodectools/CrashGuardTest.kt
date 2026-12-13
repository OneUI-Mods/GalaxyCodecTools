package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CrashGuardTest {
    @Test fun blockAfterThreeFailedStartsAndRecover() {
        var state = CrashGuard.State()
        repeat(3) { count ->
            val (allowed, next) = CrashGuard.evaluateBegin(state, 1, "host", nowMs = 1000L + count)
            assertTrue(allowed)
            assertEquals(count + 1, next.strikes)
            state = next
        }
        assertFalse(CrashGuard.evaluateBegin(state, 1, "host", nowMs = 2000).first)
        assertTrue(CrashGuard.evaluateBegin(state, 2, "host").first)
        assertTrue(CrashGuard.evaluateBegin(state, 1, "new").first)
        val (allowed, reset) = CrashGuard.evaluateBegin(state, 1, "host", resetEpoch = 1)
        assertTrue(allowed)
        assertEquals(1, reset.strikes)
        assertEquals(1L, reset.resetEpoch)
    }

    @Test fun healthyStartAndExpiredWindow() {
        val first = CrashGuard.evaluateBegin(CrashGuard.State(), 1, "host", nowMs = 1).second
        val expired = CrashGuard.evaluateBegin(first, 1, "host", nowMs = CrashGuard.STRIKE_WINDOW_MS + 2)
        assertEquals(1, expired.second.strikes)
        val healthy = CrashGuard.evaluateHealthy(1, "host", 9)
        assertFalse(healthy.disabled)
        assertEquals(0, healthy.strikes)
        assertEquals(9L, healthy.resetEpoch)
    }
}
