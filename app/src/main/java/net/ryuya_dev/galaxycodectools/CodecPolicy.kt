package net.ryuya_dev.galaxycodectools

internal enum class PriorityPreset { STOCK_ORDER, UNIVERSAL_HQ, LOW_LATENCY, CUSTOM }

internal data class CodecSettings(
    val masterEnabled: Boolean = true,
    val unlockAptxAdaptive: Boolean = false,
    val unlockAptxLl: Boolean = false,
    val unlockAptxHd: Boolean = true,
    val unlockLhdcv5: Boolean = true,
    val unlockOpus: Boolean = false,
    val offloadAptxHd: Boolean = true,
    val offloadAac: Boolean = false,
    val offloadLdac: Boolean = false,
    val preset: PriorityPreset = PriorityPreset.STOCK_ORDER,
    val custom: Map<Int, Int> = emptyMap(),
    val a2dpSinkMode: Boolean = false,
    val unlockSinkOpus: Boolean = false,
    val unlockSinkAac: Boolean = true,
    val lowLatencyMode: Boolean = false,
    val ultraLowLatencyMode: Boolean = false,
    val fastSampleRateSwitch: Boolean = true,
    val leAudioEnabled: Boolean = false,
    val leAudioUnlockOpus: Boolean = false,
    val leAudioMode: LeAudioMode = LeAudioMode.AUTO,
    // ネイティブの探索結果。ユーザー設定としては保存しない。
    val lhdcv5Supported: Boolean = true,
    val hfpLc3Swb: Boolean = false,
    val hfpAptxVoice: Boolean = false,
    val leAudioAuracastHighQuality: Boolean = false,
    val leAudioCodecExtension: Boolean = false,
    val keepHighQualityInVoip: Boolean = false,
    val disableBluetoothMic: Boolean = false,
) {
    val sscIndex get() = if (lhdcv5Supported) 8 else 7
    val lowLatencyEnabled get() = masterEnabled && lowLatencyMode
    val ultraLowLatencyEnabled get() = lowLatencyEnabled && ultraLowLatencyMode
    val sinkEnabled get() = masterEnabled && a2dpSinkMode
    val leAudioActive get() = masterEnabled && leAudioEnabled
    val hfpLc3SwbActive get() = masterEnabled && hfpLc3Swb
    val hfpAptxVoiceActive get() = masterEnabled && hfpAptxVoice
    val auracastHighQualityActive get() = masterEnabled && leAudioAuracastHighQuality
    val leAudioCodecExtensionActive get() = masterEnabled && leAudioCodecExtension
    val keepHighQualityInVoipActive get() = masterEnabled && keepHighQualityInVoip
    val disableBluetoothMicActive get() = masterEnabled && disableBluetoothMic
}

internal class LhdcLatencyAttempts<D : Any> {
    private val targets = mutableMapOf<D, Boolean>()

    @Synchronized fun reset(device: D? = null) {
        if (device == null) targets.clear() else targets.remove(device)
    }

    @Synchronized fun request(device: D, current: Long, enable: Boolean): Long? {
        if ((current and 1L != 0L) == enable || targets[device] == enable) return null
        // 非対応の相手から同じ構成が返っても、同じ目標を繰り返し要求しない。
        targets[device] = enable
        return CodecPolicy.lhdcV5LowLatencySpecific2(current, enable)
    }
}

internal object CodecPolicy {
    const val LHDCV5_LL_TAG = 0x5C000000L
    const val LHDCV5_LL_MASK = 0xFF000001L

    fun lhdcV5LowLatencySpecific2(current: Long, enable: Boolean): Long =
        (current and LHDCV5_LL_MASK.inv()) or LHDCV5_LL_TAG or if (enable) 1L else 0L

    fun hasLhdcV5LlTag(specific2: Long) = (specific2 and 0xFF000000L) == LHDCV5_LL_TAG

    // 純正配列では番号 5 と 10 が省略されることがある。9 は SSC UHQ の予約枠。
    val order = listOf(0, 1, 2, 3, 4, 5, 6, 7, 8, 9, 10)
    val stock = order.zip(listOf(1001, 2001, 3001, -1, 5001, -1, -1, 5002, 8001, 0, -1)).toMap()
    // 純正順では SSC を最優先に保ち、aptX Adaptive を LHDC v5 と LDAC より上に置く。
    val defaults = stock + mapOf(3 to 4001, 5 to 6001, 6 to 4501, 10 to 3501)
    private val universal = mapOf(5 to 9004, 4 to 9003, 7 to 9002, 3 to 9001, 8 to 8001)

    private val lowLatency = mapOf(
        10 to 9005, 5 to 9004, 7 to 9002, 2 to 9001, 0 to 8501, 8 to 8001, 6 to 4501, 3 to 4001, 1 to 2001, 4 to 1501,
    )

    // サービス側のマスクは上記の番号と別体系。
    const val CODEC_SBC = 0
    const val CODEC_AAC = 2
    const val CODEC_APTX = 8
    const val CODEC_APTX_HD = 32
    const val CODEC_LDAC = 64
    const val SSC_UHQ = 512 or 1024
    const val CODEC_APTX_ADAPTIVE = 2048
    const val CODEC_UNKNOWN = 16384

    fun shouldUnlockSinkOpus(settings: CodecSettings): Boolean =
        settings.sinkEnabled && settings.unlockSinkOpus

    fun shouldUnlockSinkAac(settings: CodecSettings): Boolean =
        settings.sinkEnabled && settings.unlockSinkAac

    // 1000000 は端末側の強制選択に予約されている。
    fun clamp(priority: Int) = priority.coerceIn(1, 999999)

    fun hasLhdcv5Gate(status: String): Boolean {
        val gates = status.split(';').singleOrNull { it.startsWith("gates=0x") } ?: return false
        val mask = gates.substringAfter("0x").toUIntOrNull(16) ?: return false
        return mask and 2u != 0u
    }

    fun unlock(
        s: CodecSettings, index: Int, lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ) = s.masterEnabled && when (index) {
        3 -> s.unlockAptxHd
        5 -> s.unlockAptxAdaptive
        6 -> s.unlockOpus
        7 -> lhdcv5Supported && s.unlockLhdcv5
        10 -> s.unlockAptxLl
        else -> false
    }

    fun priority(
        s: CodecSettings, index: Int, original: Int = stock[index] ?: 0,
        lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ): Int {
        if (!lhdcv5Supported && index in 7..9) return original
        if (!s.masterEnabled || index == 9 || index !in stock) return original
        if ((index == 5 && !s.unlockAptxAdaptive) || (index == 10 && !s.unlockAptxLl)) return original
        val unlockable = index == 3 || index == 5 || index == 6 || index == 10 || (index == 7 && lhdcv5Supported)
        if (unlockable && !unlock(s, index, lhdcv5Supported)) return -1
        val baseline = if (unlockable && original <= 0) defaults.getValue(index) else original
        return when (s.preset) {
            PriorityPreset.STOCK_ORDER -> baseline
            PriorityPreset.UNIVERSAL_HQ -> universal[index] ?: baseline
            PriorityPreset.LOW_LATENCY -> lowLatency[index] ?: baseline
            PriorityPreset.CUSTOM -> clamp(s.custom[index] ?: defaults.getValue(index))
        }
    }

    fun priorities(s: CodecSettings, source: Map<Int, Int> = stock) =
        source.map { (type, original) -> priority(s, type, original) }

    // Samsung が未認識のコーデックに SBC の ID を渡すため、実際の設定から補正する。
    fun normalizeBigDataCodecId(codecIndex: Int, rawCodecId: Int, lhdcv5Supported: Boolean = true): Int {
        if (codecIndex == 5) return CODEC_APTX_ADAPTIVE
        if (codecIndex == 10 || codecIndex == 6 || (codecIndex == 7 && lhdcv5Supported)) return CODEC_UNKNOWN
        if (rawCodecId != CODEC_SBC && rawCodecId != CODEC_UNKNOWN) return rawCodecId
        return when (codecIndex) {
            1 -> CODEC_AAC
            3 -> CODEC_APTX_HD
            4 -> CODEC_LDAC
            else -> rawCodecId
        }
    }

    fun isOffloadAllowedForCodecIndex(
        settings: CodecSettings, codecIndex: Int, lhdcv5Supported: Boolean = settings.lhdcv5Supported,
    ): Boolean? {
        if (codecIndex == 10) return false
        if (!lhdcv5Supported && codecIndex in 7..9) return null
        if (!settings.masterEnabled) return null
        return when (codecIndex) {
            6, 7, 9 -> false
            1 -> settings.offloadAac
            3 -> settings.unlockAptxHd && settings.offloadAptxHd
            4 -> settings.offloadLdac
            5 -> settings.unlockAptxAdaptive
            else -> null
        }
    }

    fun isOffloadSupportedCodec(
        s: CodecSettings, id: Int, original: Boolean, activeIndex: Int? = null,
        lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ): Boolean {
        if (activeIndex == 10) return false
        if (!lhdcv5Supported && activeIndex == 7) return original
        if (!s.masterEnabled) return original
        // 切り替え中に古いアクティブ設定が残っていても、未知の ID はオフロードしない。
        if (id == CODEC_UNKNOWN) return false
        if (id == CODEC_APTX_ADAPTIVE) return isOffloadAllowedForCodecIndex(s, 5) == true
        if (activeIndex != null) isOffloadAllowedForCodecIndex(s, activeIndex, lhdcv5Supported)?.let { return it }
        return original || when (id) {
            CODEC_AAC -> isOffloadAllowedForCodecIndex(s, 1) == true
            CODEC_APTX_HD -> isOffloadAllowedForCodecIndex(s, 3) == true
            CODEC_LDAC -> isOffloadAllowedForCodecIndex(s, 4) == true
            else -> false
        }
    }

    fun isOffloadSupportedNextCodec(
        s: CodecSettings, original: Boolean, peer: Int, ldac: Boolean, uhq: Boolean,
    ): Boolean {
        if (original || !s.masterEnabled) return original
        if (s.unlockAptxAdaptive && peer and CODEC_APTX_ADAPTIVE != 0) {
            val adPriority = priority(s, 5)
            val uhqBlocked = peer and SSC_UHQ != 0 && uhq && priority(s, s.sscIndex) > adPriority
            val ldacBlocked = peer and CODEC_LDAC != 0 && ldac && !s.offloadLdac && priority(s, 4) > adPriority
            if (!uhqBlocked && !ldacBlocked) return true
        }
        if (peer and SSC_UHQ != 0 && uhq) return false
        if (peer and CODEC_LDAC != 0 && ldac) return s.offloadLdac
        return peer and CODEC_APTX == 0 && peer and CODEC_AAC != 0 && s.offloadAac
    }

    fun checkHqCodecState(
        s: CodecSettings, original: Boolean, uhq: Boolean, activeIndex: Int? = null,
    ): Boolean {
        if (!s.masterEnabled) return original
        // 保存済みの LDAC 設定で、現在のコーデックのオフロードを止めない。
        if (activeIndex != null && isOffloadAllowedForCodecIndex(s, activeIndex) == true) return false
        return if (s.offloadLdac) uhq else original
    }

    // null は純正のオブジェクトをそのまま使う。LDAC と有効な Adaptive は形式も同期する。
    fun offloadPriority(s: CodecSettings, type: Int, original: Int): Int? {
        if (!s.masterEnabled || type !in stock || (!s.lhdcv5Supported && type in 7..9)) return null
        // 純正配列に送信番号 10 が含まれても、ソフトウェア専用のため登録しない。
        if (type == 10) return if (s.unlockAptxLl && original != -1) -1 else null
        return priority(s, type, original).takeIf {
            it != original || type == 4 || (type == 5 && s.unlockAptxAdaptive)
        }
    }

    fun offloadOrder(s: CodecSettings, original: List<Int?>): List<Int?> {
        if (!s.masterEnabled || (original.isEmpty() && !s.unlockAptxAdaptive)) return original
        val result = original.toMutableList()
        val candidates = listOf(1 to CODEC_AAC, 3 to CODEC_APTX_HD, 4 to CODEC_LDAC,
            5 to CODEC_APTX_ADAPTIVE)
        for ((index, bit) in candidates) {
            if (index in result || !isOffloadSupportedCodec(s, bit, false)) continue
            val slot = result.indexOf(null)
            if (slot >= 0) result[slot] = index
            else if (s.unlockAptxAdaptive) result.add(index)
            else break
        }
        return result
    }
}
