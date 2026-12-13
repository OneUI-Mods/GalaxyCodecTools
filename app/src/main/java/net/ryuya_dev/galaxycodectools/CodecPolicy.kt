package net.ryuya_dev.galaxycodectools

internal enum class PriorityPreset { STOCK_ORDER, UNIVERSAL_HQ, CUSTOM }

internal data class CodecSettings(
    val masterEnabled: Boolean = true,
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
) {
    val sinkEnabled get() = masterEnabled && a2dpSinkMode
}

internal object CodecPolicy {
    // 配列の位置とコーデック番号は Opus 以降でずれる。SSC UHQ の末尾は予約枠。
    val order = listOf(0, 1, 2, 3, 4, 6, 7, 8, 9)
    val stock = order.zip(listOf(1001, 2001, 3001, -1, 5001, -1, 5002, 8001, 0)).toMap()
    val defaults = stock + mapOf(3 to 4001, 6 to 4501)
    private val universal = mapOf(4 to 9003, 7 to 9002, 3 to 9001, 8 to 8001)

    // サービス側のマスクは上記の番号と別体系。
    const val CODEC_SBC = 0
    const val CODEC_AAC = 2
    const val CODEC_APTX = 8
    const val CODEC_APTX_HD = 32
    const val CODEC_LDAC = 64
    const val SSC_UHQ = 512 or 1024
    const val CODEC_UNKNOWN = 16384

    fun shouldUnlockSinkOpus(settings: CodecSettings): Boolean =
        settings.sinkEnabled && settings.unlockSinkOpus

    fun shouldUnlockSinkAac(settings: CodecSettings): Boolean =
        settings.sinkEnabled && settings.unlockSinkAac

    // 1000000 は端末側の強制選択に予約されている。
    fun clamp(priority: Int) = priority.coerceIn(1, 999999)

    fun unlock(s: CodecSettings, index: Int) = s.masterEnabled && when (index) {
        3 -> s.unlockAptxHd
        6 -> s.unlockOpus
        7 -> s.unlockLhdcv5
        else -> false
    }

    fun priority(s: CodecSettings, index: Int, original: Int = stock[index] ?: 0): Int {
        if (!s.masterEnabled || index == 9 || index !in stock) return original
        val unlockable = index == 3 || index == 6 || index == 7
        if (unlockable && !unlock(s, index)) return -1
        val baseline = if (unlockable && original <= 0) defaults.getValue(index) else original
        return when (s.preset) {
            PriorityPreset.STOCK_ORDER -> baseline
            PriorityPreset.UNIVERSAL_HQ -> universal[index] ?: baseline
            PriorityPreset.CUSTOM -> clamp(s.custom[index] ?: defaults.getValue(index))
        }
    }

    fun priorities(s: CodecSettings, source: Map<Int, Int> = stock) =
        source.map { (type, original) -> priority(s, type, original) }

    // Samsung が未認識のコーデックに SBC の ID を渡すため、実際の設定から補正する。
    fun normalizeBigDataCodecId(codecIndex: Int, rawCodecId: Int): Int {
        if (codecIndex == 6 || codecIndex == 7) return CODEC_UNKNOWN
        if (rawCodecId != CODEC_SBC && rawCodecId != CODEC_UNKNOWN) return rawCodecId
        return when (codecIndex) {
            1 -> CODEC_AAC
            3 -> CODEC_APTX_HD
            4 -> CODEC_LDAC
            else -> rawCodecId
        }
    }

    fun isOffloadAllowedForCodecIndex(settings: CodecSettings, codecIndex: Int): Boolean? {
        if (!settings.masterEnabled) return null
        return when (codecIndex) {
            6, 7, 9 -> false
            1 -> settings.offloadAac
            3 -> settings.unlockAptxHd && settings.offloadAptxHd
            4 -> settings.offloadLdac
            else -> null
        }
    }

    fun isOffloadSupportedCodec(
        s: CodecSettings, id: Int, original: Boolean, activeIndex: Int? = null,
    ): Boolean {
        if (!s.masterEnabled) return original
        // 切り替え中に古いアクティブ設定が残っていても、未知の ID はオフロードしない。
        if (id == CODEC_UNKNOWN) return false
        if (activeIndex != null) isOffloadAllowedForCodecIndex(s, activeIndex)?.let { return it }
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
        if (peer and SSC_UHQ != 0 && uhq) return false
        if (peer and CODEC_LDAC != 0 && ldac) return s.offloadLdac
        return peer and CODEC_APTX == 0 && peer and CODEC_AAC != 0 && s.offloadAac
    }

    fun checkHqCodecState(s: CodecSettings, original: Boolean, uhq: Boolean) =
        if (s.masterEnabled && s.offloadLdac) uhq else original

    fun offloadOrder(s: CodecSettings, original: List<Int?>): List<Int?> {
        if (!s.masterEnabled || original.isEmpty()) return original
        val result = original.toMutableList()
        for ((index, bit) in listOf(1 to CODEC_AAC, 3 to CODEC_APTX_HD, 4 to CODEC_LDAC)) {
            if (index in result || !isOffloadSupportedCodec(s, bit, false)) continue
            val slot = result.indexOf(null)
            if (slot < 0) break
            result[slot] = index
        }
        return result
    }
}
