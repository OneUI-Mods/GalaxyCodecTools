package net.ryuya_dev.galaxycodectools

/** オフに戻すときは、このモジュールが実際に書き換えた機器だけを扱う。 */
internal class Lc3Overrides<D : Any>(previous: Map<D, Int> = emptyMap()) {
    private val originals = java.util.concurrent.ConcurrentHashMap(previous)

    fun owns(device: D) = originals.containsKey(device)
    fun snapshot(): Map<D, Int> = originals.toMap()
    fun hasChanges() = originals.isNotEmpty()

    // 反映処理はメインスレッドで直列化し、フック側からは所有状態だけを参照する。
    fun sync(enabled: Boolean, supported: Collection<D>, read: (D) -> Int?, write: (D, Boolean) -> Boolean): Boolean {
        var complete = true
        if (!enabled) {
            for ((device, original) in originals.toMap()) {
                if (write(device, original == HeadsetPolicy.SCO_SETTING_ENABLED)) originals.remove(device)
                else complete = false
            }
            return complete
        }
        for (device in supported) {
            val original = originals[device] ?: read(device)
            when (original) {
                // 未設定は真偽値の API で復元できないため、取得時の一時的な補正だけを使う。
                HeadsetPolicy.SCO_SETTING_ENABLED, HeadsetPolicy.SCO_SETTING_UNSET -> continue
                HeadsetPolicy.SCO_SETTING_DISABLED -> {
                    if (write(device, true)) originals[device] = original
                    else complete = false
                }
                else -> complete = false
            }
        }
        return complete
    }
}

internal object HeadsetPolicy {
    const val SCO_CODEC_LC3_SWB = 4
    const val SWB_CODEC_LC3 = 0
    const val SWB_CODEC_APTX = 1
    const val SCO_SETTING_UNSET = -2
    const val SCO_SETTING_DISABLED = 0
    const val SCO_SETTING_ENABLED = 1

    fun shouldBlockVirtualVoiceCall(keepHighQualityInVoipActive: Boolean, isRealCallActive: Boolean): Boolean =
        shouldBlockVirtualVoiceCall(keepHighQualityInVoipActive, false, isRealCallActive)

    fun shouldBlockVirtualVoiceCall(
        keepHighQualityInVoipActive: Boolean, disableBluetoothMicActive: Boolean, isRealCallActive: Boolean,
    ): Boolean = (keepHighQualityInVoipActive || disableBluetoothMicActive) && !isRealCallActive

    fun shouldBlockVoiceRecognition(disableBluetoothMicActive: Boolean) = disableBluetoothMicActive

    fun overrideScoCodecEnabled(hfpLc3SwbActive: Boolean, codec: Int, stockValue: Int): Int =
        if (hfpLc3SwbActive && codec == SCO_CODEC_LC3_SWB &&
            (stockValue == SCO_SETTING_UNSET || stockValue == SCO_SETTING_DISABLED)) SCO_SETTING_ENABLED
        else stockValue

    fun shouldBlockScoCodecDisable(hfpLc3SwbActive: Boolean, codec: Int, enable: Boolean): Boolean =
        hfpLc3SwbActive && codec == SCO_CODEC_LC3_SWB && !enable

    fun overrideAptxSwbEnable(hfpAptxVoiceActive: Boolean, swbCodec: Int, requestedEnable: Boolean): Boolean =
        if (hfpAptxVoiceActive && swbCodec == SWB_CODEC_APTX) true else requestedEnable

    // HAL の通知値は SCO 保存設定とは別の列挙値。未知の通知では直近の観測を維持する。
    fun swbEvent(swbCodec: Int, config: Int): String? = when (config) {
        0, 1 -> "off"
        2 -> when (swbCodec) {
            SWB_CODEC_LC3 -> "lc3_swb"
            SWB_CODEC_APTX -> "aptx_voice"
            else -> null
        }
        else -> null
    }

    fun formatStateSummary(
        status: String, lc3SwbActive: Boolean, aptxVoiceActive: Boolean, activeSwb: String?, lc3SupportedCount: Int,
        voipKeepHq: Boolean = false, voipBlocked: Long = 0L, btMicOff: Boolean = false, voiceBlocked: Long = 0L,
    ): String = "$status;lc3Swb=$lc3SwbActive;aptxVoice=$aptxVoiceActive;" +
        "activeSwb=${activeSwb ?: "-"};lc3Supported=$lc3SupportedCount;voipKeepHq=$voipKeepHq;voipBlocked=$voipBlocked" +
        (if (btMicOff || voiceBlocked > 0) ";btMicOff=$btMicOff;voiceBlocked=$voiceBlocked" else "")
}
