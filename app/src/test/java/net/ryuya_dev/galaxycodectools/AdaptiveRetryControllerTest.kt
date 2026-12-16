package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptiveRetryControllerTest {
    @Test fun relaxesOnlyRatesRestrictedByCompatibility() {
        for (rate in listOf(0, 1, 2, 8)) {
            assertFalse(shouldRelaxSampleRateForRetry(rate, 0))
            assertEquals(rate == 1, shouldRelaxSampleRateForRetry(rate, 1))
            assertEquals(rate != 0, shouldRelaxSampleRateForRetry(rate, 2))
        }
    }

    @Test fun requiresSelectablePeerCodec() {
        assertTrue(peerSupportsCodecIndex(listOf(0, 1, 3), 3))
        assertFalse(peerSupportsCodecIndex(listOf(0, 1, 3), 5))
        assertFalse(peerSupportsCodecIndex(emptyList(), 0))
    }

    private var now = 0L
    private val controller = AdaptiveRetryController(clockMs = { now })

    @Test fun requiresBothCountersAndConfirmedFallback() {
        assertFalse(controller.shouldRetry(1, 1, 1))
        controller.recordRequest(5, 4, 0)
        assertFalse(controller.shouldRetry(1, 4, 1))
        assertFalse(controller.shouldRetry(1, 5, 0))
        assertFalse(controller.shouldRetry(null, 5, 1))
        assertTrue(controller.shouldRetry(1, 5, 1))
        assertEquals(1, controller.attempt)
        assertFalse(controller.shouldRetry(1, 5, 1))
    }

    @Test fun allowsTwoStageFallbackThenAppliesCooldown() {
        controller.recordRequest(5, 0, 0)
        assertTrue(controller.shouldRetry(4, 1, 1))
        assertEquals(1, controller.attempt)
        // 同一操作内で Level 1 → Level 2 まで連続到達できること。
        now = 500
        assertTrue(controller.shouldRetry(4, 2, 2))
        assertEquals(2, controller.attempt)
        // 上限到達後は 10 秒クールダウンに入り、同じ接続での新規要求でも再送を抑止する。
        now = 10_499
        controller.recordRequest(5, 2, 2)
        assertFalse(controller.shouldRetry(4, 3, 3))
        now = 10_500
        controller.recordRequest(5, 2, 2)
        assertTrue(controller.shouldRetry(4, 3, 3))
        assertEquals(1, controller.attempt)
    }

    @Test fun retryDoesNotRegisterItselfOrEscapeTheLimit() {
        val retry = AdaptiveRetryController(cooldownMs = 100, clockMs = { now })
        retry.recordRequest(5, 0, 0)
        assertTrue(retry.shouldRetry(0, 1, 1))
        retry.resend {
            assertTrue(retry.inRetry)
            retry.recordRequest(5, 0, 0)
        }
        assertFalse(retry.inRetry)
        now = 100
        assertFalse(retry.shouldRetry(0, 1, 1))
        assertTrue(retry.shouldRetry(0, 2, 2))
        now = 200
        assertFalse(retry.shouldRetry(0, 3, 3))
        assertEquals(2, retry.attempt)
        runCatching { retry.resend { error("再送失敗") } }
        assertFalse(retry.inRetry)
    }

    @Test fun successOrNewCodecCancelsTheRequest() {
        controller.recordRequest(5, 0, 0)
        assertTrue(controller.shouldRetry(4, 1, 1))
        assertFalse(controller.shouldRetry(5, 1, 1))
        assertEquals(0, controller.attempt)
        assertFalse(controller.shouldRetry(4, 2, 2))
        controller.recordRequest(5, 1, 1)
        assertTrue(controller.shouldRetry(4, 2, 2))
        controller.recordRequest(3, 2, 2)
        assertEquals(0, controller.attempt)
        assertFalse(controller.shouldRetry(3, 3, 3))
    }

    @Test fun expiresAfterThreeSecondsAndCancelsOnPeerChange() {
        controller.recordRequest(5, 0, 0)
        now = 3_001
        assertFalse(controller.shouldRetry(0, 1, 1))
        controller.recordRequest(5, 1, 1)
        assertFalse(controller.shouldRetry(0, 1, 0))
        assertFalse(controller.shouldRetry(0, 2, 2))
        controller.recordRequest(5, 2, 0)
        now += 3_000
        assertTrue(controller.shouldRetry(0, 3, 1))
    }
}
