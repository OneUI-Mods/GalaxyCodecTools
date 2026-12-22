package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Test

class FastSwitchPolicyTest {
    private val policy = FastSwitchPolicy

    @Test fun onlyShortensEnabledReconfigurationInsideInclusiveRange() {
        for (delay in listOf(-1, 0, 20, 49, 50, 100, 150, 151, 500, Int.MAX_VALUE)) {
            assertEquals(delay, policy.shortenReconfigDelay(false, delay))
            assertEquals(if (delay in 50..150) 20 else delay, policy.shortenReconfigDelay(true, delay))
        }
    }

    @Test fun onlySuccessfulA2dpChangesCanArmTheNextMessage() {
        assertEquals(2, policy.A2DP_PROFILE_ID)
        for (hook in listOf(false, true)) {
            for (profile in listOf(null, 0, 1, 11, 22, 26)) {
                assertEquals(500 to false, policy.shortenConfigChangeReturn(true, profile, 500, hook))
            }
            for (delay in listOf(-1, 0)) {
                assertEquals(delay to false, policy.shortenConfigChangeReturn(true, 2, delay, hook))
            }
            assertEquals(500 to false, policy.shortenConfigChangeReturn(false, 2, 500, hook))
        }
        for (delay in listOf(1, 500)) {
            assertEquals(1 to true, policy.shortenConfigChangeReturn(true, 2, delay, true))
            assertEquals(0 to false, policy.shortenConfigChangeReturn(true, 2, delay, false))
        }
    }

    private fun send(
        enabled: Boolean = true, armed: Boolean = true, elapsed: Long = 0L,
        msg: Int = 35, expected: Int = policy.DEFAULT_MSG_CHECK_MUTE_MUSIC,
        arg1: Int = 0, arg2: Int = 0, obj: Any? = null, delay: Int = 201,
    ) = policy.shortenUnmuteSendDelay(enabled, armed, 1_000L + elapsed, 1_000L + policy.PENDING_UNMUTE_WINDOW_MS,
        msg, expected, arg1, arg2, obj, delay)

    @Test fun deadlineIsInclusiveAndAnExpiredRequestIsAlwaysDiscarded() {
        assertEquals(20 to true, send(elapsed = 100))
        assertEquals(201 to true, send(elapsed = 101))
        assertEquals(201 to true, send(elapsed = 101, msg = 1))
        assertEquals(201 to false, send(armed = false, elapsed = 101))
        assertEquals(201 to false, send(armed = false))
    }

    @Test fun unrelatedMessagesPreservePendingRequestAndResolvedIdWins() {
        assertEquals(201 to false, send(msg = 34))
        assertEquals(201 to false, send(arg1 = 1))
        assertEquals(201 to false, send(arg2 = -1))
        assertEquals(201 to false, send(obj = Any()))
        assertEquals(201 to false, send(expected = 47))
        assertEquals(20 to true, send(expected = 47, msg = 47))
    }

    @Test fun matchingMessageIsConsumedEvenWhenItNeedsNoChange() {
        assertEquals(201 to true, send(enabled = false))
        for (delay in listOf(-1, 0, 1, 19, 20)) assertEquals(delay to true, send(delay = delay))
        for (delay in listOf(21, 201, 700)) assertEquals(20 to true, send(delay = delay))
    }
}
