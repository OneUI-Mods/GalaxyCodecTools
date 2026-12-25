package net.ryuya_dev.galaxycodectools

import java.util.concurrent.FutureTask
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FastSwitchPolicyTest {
    private val policy = FastSwitchPolicy

    @Test fun onlyShortensEnabledReconfigurationInsideInclusiveRange() {
        for (delay in listOf(-1, 0, 20, 49, 50, 100, 150, 151, 500, Int.MAX_VALUE)) {
            assertEquals(delay, policy.shortenReconfigDelay(false, delay))
            assertEquals(if (delay in 50..150) 20 else delay, policy.shortenReconfigDelay(true, delay))
        }
    }

    @Test fun onlyEnabledConfigChangesSkipTheMuteDecision() {
        val expected = policy.DEFAULT_MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE
        assertEquals(11, expected)
        assertTrue(policy.suppressConfigChangeMute(true, 11, expected))
        assertFalse(policy.suppressConfigChangeMute(false, 11, expected))
        for (msg in listOf(0, 2, 7, 10, 12, 35, 46, 49)) {
            assertFalse(policy.suppressConfigChangeMute(true, msg, expected))
        }
    }

    @Test fun vendorConfigChangeIdReplacesTheDefault() {
        assertTrue(policy.suppressConfigChangeMute(true, 53, 53))
        assertFalse(policy.suppressConfigChangeMute(true, 11, 53))
        assertFalse(policy.suppressConfigChangeMute(false, 53, 53))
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

    @Test fun coldStartAndMasterOffLeaveStockAudioUntouched() {
        val cold = SystemAudioSettings()
        val disabled = cold.copy(keepHighQualityInVoip = true, disableBluetoothMic = true)
        for (settings in listOf(cold, disabled)) {
            assertFalse(settings.masterEnabled)
            assertFalse(settings.routingEnabled)
            assertFalse(policy.suppressConfigChangeMute(settings.fastSwitchEnabled, 11, 11))
            assertEquals(100 to false, policy.shortenConfigChangeReturn(settings.fastSwitchEnabled, 2, 100, true))
        }
        val loaded = disabled.copy(masterEnabled = true)
        assertTrue(loaded.fastSwitchEnabled)
        assertTrue(loaded.routingEnabled)
    }

    @Test fun repeatedSyncFailuresBackOffUntilSuccessOrRetirement() {
        val queue = ArrayDeque<Pair<Long, FutureTask<Unit>>>()
        var retired = false
        var available = false
        var attempts = 0
        var starts = 0
        val loop = SystemSettingsRefresh(
            retired = { retired },
            exchange = { attempts++; available },
            schedule = { delay, action -> FutureTask<Unit> { action() }.also { queue.addLast(delay to it) } },
            onReady = { starts++ },
        )
        loop.refresh()
        for (seconds in listOf(30L, 60L, 120L, 240L, 300L, 300L)) {
            assertEquals(1, queue.size)
            val (delay, task) = queue.removeFirst()
            assertEquals(seconds * 1000, delay)
            task.run()
            task.get()
            assertEquals(0, starts)
        }
        available = true
        queue.removeFirst().second.run()
        assertEquals(8, attempts)
        assertTrue(queue.isEmpty())
        assertEquals(1, starts)

        available = false
        loop.refresh()
        assertEquals(30_000L, queue.first().first)
        available = true
        loop.refresh()
        assertTrue(queue.removeFirst().second.isCancelled)
        assertEquals(1, starts)
        available = false
        loop.refresh()
        retired = true
        val previous = attempts
        queue.removeFirst().second.run()
        assertEquals(previous, attempts)
        assertTrue(queue.isEmpty())
    }
}
