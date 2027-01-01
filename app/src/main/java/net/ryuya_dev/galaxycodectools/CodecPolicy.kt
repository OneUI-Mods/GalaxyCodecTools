package net.ryuya_dev.galaxycodectools

internal enum class PriorityPreset { STOCK_ORDER, UNIVERSAL_HQ, LOW_LATENCY, CUSTOM }

internal enum class SbcXqMode(val nativeCode: Int) {
    OFF(0), AUTO(1), MAX_3M(2), XQ_551(3), XQ_452(4),
}

internal enum class LhdcBitrate(val qualityIndex: Int) {
    AUTO(9), MID_500(6), HIGH_900(7), HIGH_1000(8),
}

internal data class CodecSettings(
    val masterEnabled: Boolean = true,
    val unlockAptxAdaptive: Boolean = false,
    val unlockAptxLl: Boolean = false,
    val unlockAptxHd: Boolean = true,
    val unlockLhdcv5: Boolean = true,
    val unlockLhdcv5Beta: Boolean = false,
    val lhdcBitrate: LhdcBitrate = LhdcBitrate.AUTO,
    val unlockOpus: Boolean = false,
    val offloadAptxHd: Boolean = true,
    val offloadAac: Boolean = false,
    val offloadLdac: Boolean = false,
    val sbcXqMode: SbcXqMode = SbcXqMode.OFF,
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
    val lhdcv5SwReady: Boolean = false,
    val sbcXqOffloadSupported: Boolean = false,
    val sbcXqDynamicOffloadGate: Boolean = false,
    val hfpLc3Swb: Boolean = false,
    val hfpAptxVoice: Boolean = false,
    val leAudioAuracastHighQuality: Boolean = false,
    val leAudioCodecExtension: Boolean = false,
    val keepHighQualityInVoip: Boolean = false,
    val disableBluetoothMic: Boolean = false,
) {
    val sbcXqActive get() = masterEnabled && sbcXqMode != SbcXqMode.OFF
    fun sbcXqChangedFrom(previous: CodecSettings) =
        sbcXqMode != previous.sbcXqMode || sbcXqActive != previous.sbcXqActive

    // Samsung の ADSP はモノラル以外を Joint Stereo に固定するため、Dual Channel は使えない。
    val sbcXqHardwareOffload get() = false
    val sbcXqSoftwareOnly get() = sbcXqActive
    val lhdcv5Index get() = if (lhdcv5Supported) 7 else 11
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

internal class LhdcBitrateAttempts<D : Any> {
    private val targets = mutableMapOf<D, Pair<LhdcBitrate, Int>>()

    @Synchronized fun reset(device: D? = null) {
        if (device == null) targets.clear() else targets.remove(device)
    }

    @Synchronized fun request(
        device: D,
        current: Long,
        target: LhdcBitrate,
        currentSampleRate: Int = 0,
        targetSampleRate: Int = currentSampleRate,
    ): Long? {
        val key = target to targetSampleRate
        val previous = targets[device]
        if (previous == key) return null
        val quality = CodecPolicy.lhdcV5QualityIndex(current)
        val rateMatches = currentSampleRate == targetSampleRate
        // 既定の自動設定では未指定のまま接続できる。固定値から自動に戻すときは明示的に送る。
        if ((quality == target.qualityIndex && rateMatches) ||
            (target == LhdcBitrate.AUTO && quality == null && previous == null && rateMatches)) {
            targets.remove(device)
            return null
        }
        // 上限が 400 kbps の機器が低い値を返しても、切断か目標変更まで再要求しない。
        targets[device] = key
        return CodecPolicy.lhdcV5QualitySpecific1(target, current)
    }
}

internal object CodecPolicy {
    const val LHDCV5_QUALITY_TAG = 0x8000L
    const val LHDCV5_QUALITY_TAG_MASK = 0xC000L

    // 純正と同様にタグと下位 8 ビットだけを更新し、他の機能の設定を残す。
    private const val LHDCV5_QUALITY_MASK = LHDCV5_QUALITY_TAG_MASK or 0xffL

    fun lhdcV5QualitySpecific1(bitrate: LhdcBitrate, current: Long = 0L) =
        (current and LHDCV5_QUALITY_MASK.inv()) or LHDCV5_QUALITY_TAG or bitrate.qualityIndex.toLong()

    fun lhdcV5QualityIndex(specific1: Long): Int? =
        if (specific1 and LHDCV5_QUALITY_TAG_MASK == LHDCV5_QUALITY_TAG) (specific1 and 0xffL).toInt() else null

    fun lhdcV5PreferenceSpecific1(s: CodecSettings, type: Int, current: Long): Long =
        if (type == s.lhdcv5Index && unlock(s, type) && s.lhdcBitrate != LhdcBitrate.AUTO &&
            (current and LHDCV5_QUALITY_MASK == 0L || lhdcV5QualityIndex(current) == LhdcBitrate.AUTO.qualityIndex))
            lhdcV5QualitySpecific1(s.lhdcBitrate, current) else current

    // @Fexture69 さんの提案に感謝。接続中の通知で一度だけの要求を消費しない。
    fun shouldApplyLhdcBitrate(toggled: Boolean, connectionState: Int?): Boolean =
        toggled || connectionState == null || connectionState == 2

    fun shouldRecheckLhdc(s: CodecSettings): Boolean {
        if (!s.masterEnabled || !(s.lhdcv5Supported || s.unlockLhdcv5Beta)) return false
        val wantBitrate = unlock(s, s.lhdcv5Index) && s.lhdcBitrate != LhdcBitrate.AUTO
        val wantLatency = s.lowLatencyEnabled
        return wantBitrate || wantLatency
    }

    private const val SAMPLE_RATE_44100 = 1
    private const val SAMPLE_RATE_48000 = 2
    private const val SAMPLE_RATE_96000 = 8

    // 44.1/48 kHz では 900 kbps が上限のため、相手が対応する場合だけ 96 kHz を選ぶ。
    fun lhdcV5TargetSampleRate(bitrate: LhdcBitrate, currentSampleRate: Int, selectableSampleRates: Int): Int {
        if (bitrate != LhdcBitrate.HIGH_1000) return currentSampleRate
        if ((currentSampleRate == SAMPLE_RATE_44100 || currentSampleRate == SAMPLE_RATE_48000) &&
            (selectableSampleRates and SAMPLE_RATE_96000) != 0) {
            return SAMPLE_RATE_96000
        }
        return currentSampleRate
    }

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

    // 探索開始前の gates=0x0 は非搭載の根拠にならない。
    fun measuredLhdcv5Gate(status: String): Boolean? {
        val gates = status.split(';').singleOrNull { it.startsWith("gates=0x") } ?: return null
        val mask = gates.substringAfter("0x").toUIntOrNull(16)?.takeIf { it != 0u } ?: return null
        return mask and 2u != 0u
    }

    fun hasLhdcv5Gate(status: String) = measuredLhdcv5Gate(status) == true

    fun lhdcv5SoftwareReady(status: String): Boolean {
        if (measuredLhdcv5Gate(status) != false) return false
        val fields = status.split(';')
        val sink = fields.filter { it.startsWith("sink_sbc_idx=") }
        if (sink.isNotEmpty() && (sink.singleOrNull()?.substringAfter('=')?.toIntOrNull() ?: -1) < 12) return false
        return fields.singleOrNull { it.startsWith("lhdcv5_sw_ready=") } == "lhdcv5_sw_ready=1" &&
            fields.singleOrNull { it.startsWith("state=") } in setOf("state=installed", "state=partial")
    }

    fun unlock(
        s: CodecSettings, index: Int, lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ) = s.masterEnabled && when (index) {
        3 -> s.unlockAptxHd
        5 -> s.unlockAptxAdaptive
        6 -> s.unlockOpus
        7 -> lhdcv5Supported && s.unlockLhdcv5
        10 -> s.unlockAptxLl
        11 -> !lhdcv5Supported && s.unlockLhdcv5Beta
        else -> false
    }

    fun priority(
        s: CodecSettings, index: Int, original: Int = stock[index] ?: 0,
        lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ): Int {
        if (index == 11 && unlock(s, index, lhdcv5Supported)) {
            // 設定画面の LHDC v5 欄は世代をまたいで共用し、SSC の優先度には適用しない。
            return when (s.preset) {
                PriorityPreset.STOCK_ORDER -> defaults.getValue(7)
                PriorityPreset.UNIVERSAL_HQ -> universal.getValue(7)
                PriorityPreset.LOW_LATENCY -> lowLatency.getValue(7)
                PriorityPreset.CUSTOM -> clamp(s.custom[11] ?: s.custom[7] ?: defaults.getValue(7))
            }
        }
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
        (if (unlock(s, 11) && 11 !in source) source + (11 to -1) else source)
            .map { (type, original) -> priority(s, type, original) }

    // Samsung が未認識のコーデックに SBC の ID を渡すため、実際の設定から補正する。
    fun normalizeBigDataCodecId(codecIndex: Int, rawCodecId: Int, lhdcv5Supported: Boolean = true): Int {
        if (codecIndex == 5) return CODEC_APTX_ADAPTIVE
        if (codecIndex == 10 || codecIndex == 6 || codecIndex == (if (lhdcv5Supported) 7 else 11)) return CODEC_UNKNOWN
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
        if (codecIndex == 10 || (codecIndex == 11 && unlock(settings, 11, lhdcv5Supported))) return false
        if (!settings.masterEnabled) return null
        if (!lhdcv5Supported && codecIndex in 7..9) return if (codecIndex == 8) false else null
        return when (codecIndex) {
            // XQ がオフなら標準 SBC の経路選択を維持する。
            0 -> if (settings.sbcXqSoftwareOnly) false else null
            6, 7, 9 -> false
            1 -> settings.offloadAac
            3 -> settings.unlockAptxHd && settings.offloadAptxHd
            4 -> settings.offloadLdac
            5 -> settings.unlockAptxAdaptive
            else -> null
        }
    }

    // MultiSound や DualPlay などで純正が無効にしたオフロードは有効に戻さない。
    fun resolveOffloadAdvanceMode(
        settings: CodecSettings, codecIndex: Int?, requestedOffload: Boolean,
        lhdcv5Supported: Boolean = settings.lhdcv5Supported,
    ): Boolean {
        if (settings.masterEnabled && codecIndex != null &&
            isOffloadAllowedForCodecIndex(settings, codecIndex, lhdcv5Supported) == false) return false
        return requestedOffload
    }

    fun isOffloadSupportedCodec(
        s: CodecSettings, id: Int, original: Boolean, activeIndex: Int? = null,
        lhdcv5Supported: Boolean = s.lhdcv5Supported,
    ): Boolean {
        if (!s.masterEnabled) return original
        if (id == CODEC_UNKNOWN) return false
        // 未登録のコーデックにも SBC の ID が渡されるため、この場合だけ実際の設定を優先する。
        if (id == CODEC_SBC) {
            if (activeIndex == null) return original && !s.sbcXqSoftwareOnly
            return isOffloadAllowedForCodecIndex(s, activeIndex, lhdcv5Supported) ?: original
        }
        if (id == CODEC_APTX_ADAPTIVE) {
            if (activeIndex == 10 || (activeIndex == 11 && unlock(s, 11, lhdcv5Supported))) return false
            return isOffloadAllowedForCodecIndex(s, 5) == true
        }
        // 切替直後の BluetoothCodecStatus には前のコーデックが残ることがある。
        val expectedIndex = when (id) {
            CODEC_AAC -> 1
            CODEC_APTX -> 2
            CODEC_APTX_HD -> 3
            CODEC_LDAC -> 4
            128 -> s.sscIndex
            256 -> s.sscIndex + 1
            else -> null
        }
        if (activeIndex != null && activeIndex == expectedIndex)
            isOffloadAllowedForCodecIndex(s, activeIndex, lhdcv5Supported)?.let { return it }
        return original || when (id) {
            CODEC_AAC -> isOffloadAllowedForCodecIndex(s, 1) == true
            CODEC_APTX_HD -> isOffloadAllowedForCodecIndex(s, 3) == true
            CODEC_LDAC -> isOffloadAllowedForCodecIndex(s, 4) == true
            else -> false
        }
    }

    fun isOffloadSupportedNextCodec(
        s: CodecSettings, original: Boolean, peer: Int, ldac: Boolean, uhq: Boolean, activeIndex: Int? = null,
    ): Boolean {
        if (s.masterEnabled && activeIndex != null && isOffloadAllowedForCodecIndex(s, activeIndex) == false) return false
        if (original || !s.masterEnabled) return original
        if (s.unlockAptxAdaptive && peer and CODEC_APTX_ADAPTIVE != 0) {
            val adPriority = priority(s, 5)
            // 純正 LHDC のない世代の番号 7 には、共通表の SSC の優先度を使う。
            val sscPriority = if (s.lhdcv5Supported) priority(s, 8) else stock.getValue(8)
            val uhqBlocked = peer and SSC_UHQ != 0 && uhq && sscPriority > adPriority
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
        if (type == 11 && unlock(s, 11) && original != -1) return -1
        if (!s.masterEnabled || type !in stock || (!s.lhdcv5Supported && type in 7..9)) return null
        if (type == 0 && s.sbcXqSoftwareOnly && !s.sbcXqDynamicOffloadGate) return -1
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
