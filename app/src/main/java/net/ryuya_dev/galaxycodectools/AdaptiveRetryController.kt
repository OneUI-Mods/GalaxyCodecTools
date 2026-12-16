package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.os.SystemClock

internal fun shouldRelaxSampleRateForRetry(sampleRate: Int, compatLevel: Int): Boolean = when {
    compatLevel >= 2 -> sampleRate != BluetoothCodecConfig.SAMPLE_RATE_NONE
    compatLevel == 1 -> sampleRate == BluetoothCodecConfig.SAMPLE_RATE_44100
    else -> false
}

internal fun peerSupportsCodecIndex(selectableIndices: Collection<Int>, requestedType: Int) =
    requestedType in selectableIndices

internal class AdaptiveRetryController(
    private val cooldownMs: Long = 10_000L,
    private val maxRetries: Int = 2,
    private val windowMs: Long = 3_000L,
    private val clockMs: () -> Long = SystemClock::uptimeMillis,
) {
    private var requestedAt: Long? = null
    private var cooldownUntil: Long? = null
    private var baselineRejHits = 0L
    private var baselineCompatLevel = 0
    var attempt = 0
        private set

    // 反射呼び出しで同じスレッドのフックに戻った場合だけ、要求の再登録を止める。
    private val retryThread = ThreadLocal<Boolean>()
    val inRetry get() = retryThread.get() == true

    fun resend(action: () -> Unit) {
        retryThread.set(true)
        try {
            action()
        } finally {
            retryThread.remove()
        }
    }

    @Synchronized fun reset() {
        requestedAt = null
        cooldownUntil = null
        attempt = 0
    }

    @Synchronized fun recordRequest(codecIndex: Int, rejHits: Long, compatLevel: Int) {
        if (inRetry) return
        if (codecIndex != 5) return reset()
        if (compatLevel < baselineCompatLevel || rejHits < baselineRejHits) reset()
        val now = clockMs()
        if (cooldownUntil?.let { now >= it } == true) {
            cooldownUntil = null
            attempt = 0
        }
        requestedAt = now
        baselineRejHits = rejHits
        baselineCompatLevel = compatLevel
    }

    @Synchronized fun shouldRetry(currentCodecIndex: Int?, rejHits: Long, compatLevel: Int): Boolean {
        if (currentCodecIndex == 5 || compatLevel < baselineCompatLevel || rejHits < baselineRejHits) {
            reset()
            return false
        }
        val start = requestedAt ?: return false
        val now = clockMs()
        if (now - start !in 0..windowMs || currentCodecIndex == null || inRetry) return false
        if (cooldownUntil?.let { now < it } == true) return false
        if (rejHits <= baselineRejHits || compatLevel <= baselineCompatLevel || attempt >= maxRetries) return false
        requestedAt = now
        baselineRejHits = rejHits
        baselineCompatLevel = compatLevel
        attempt++
        // 上限回数を使い切った後のみクールダウンへ入り、1 回の操作内で Level 1 → 2 まで連続到達させる。
        if (attempt >= maxRetries) cooldownUntil = now + cooldownMs
        return true
    }
}

internal data class NormalizedAdaptivePreference(
    val sampleRate: Int,
    val bitsPerSample: Int,
    val channelMode: Int,
    val priority: Int,
    val changed: Boolean,
)

private fun selectableValue(value: Int, mask: Int): Int {
    if (value <= 0 || (value and (value - 1)) != 0) return 0
    return if (mask == 0 || (mask and value) != 0) value else 0
}

internal fun normalizeSelectablePreference(
    sampleRate: Int, bitsPerSample: Int, channelMode: Int, priority: Int,
    selectableSampleRates: Int, selectableBitsPerSample: Int, selectableChannelModes: Int,
): NormalizedAdaptivePreference {
    val rate = selectableValue(sampleRate, selectableSampleRates)
    val bits = selectableValue(bitsPerSample, selectableBitsPerSample)
    val channel = selectableValue(channelMode, selectableChannelModes)
    val nextPriority = priority.coerceAtLeast(BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST)
    return NormalizedAdaptivePreference(rate, bits, channel, nextPriority,
        rate != sampleRate || bits != bitsPerSample || channel != channelMode || nextPriority != priority)
}

internal fun normalizeAdaptivePreference(
    sampleRate: Int, bitsPerSample: Int, channelMode: Int, priority: Int,
    selectableSampleRates: Int, compatLevel: Int, extendedCodecIdMatches: Boolean,
): NormalizedAdaptivePreference {
    val next = normalizeSelectablePreference(sampleRate, bitsPerSample, channelMode, priority,
        selectableSampleRates, BluetoothCodecConfig.BITS_PER_SAMPLE_24, BluetoothCodecConfig.CHANNEL_MODE_STEREO)
    val relax = shouldRelaxSampleRateForRetry(next.sampleRate, compatLevel)
    if (!relax && extendedCodecIdMatches) return next
    return next.copy(sampleRate = if (relax) BluetoothCodecConfig.SAMPLE_RATE_NONE else next.sampleRate, changed = true)
}

internal fun shouldOverrideCurrentPeerCodec(sameFeedingParameters: Boolean, sameCodecSpecific: Boolean) =
    !sameFeedingParameters || !sameCodecSpecific

internal fun sameAdaptiveCodecSpecific(currentCs4: Long, requestedCs4: Long) =
    requestedCs4 == 0L || currentCs4 == requestedCs4

internal fun detectPreferenceBlockReason(
    hasDevice: Boolean, dualPlay: Boolean, hasCodecStatus: Boolean, hasMandatoryCodec: Boolean, selectable: Boolean,
    ldacDisabled: Boolean = false, uhqDisabled: Boolean = false, invalidLegacyCodecType: Boolean = false,
): String? = when {
    !hasDevice -> "no_device"
    dualPlay -> "dual_play"
    ldacDisabled -> "ldac_disabled"
    uhqDisabled -> "uhq_disabled"
    invalidLegacyCodecType -> "invalid_legacy_codec_type"
    !hasCodecStatus -> "no_codec_status"
    !hasMandatoryCodec -> "no_mandatory_codec"
    !selectable -> "not_selectable"
    else -> null
}
