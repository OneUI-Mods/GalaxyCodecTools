package net.ryuya_dev.galaxycodectools

internal enum class LeAudioMode { AUTO, HIGH_QUALITY, LOW_LATENCY }

internal const val LE_AUDIO_PROBE_TIMEOUT_MS = 25_000L

internal data class LeAudioCodecSpec(
    val codecType: Int,
    val priority: Int = LeAudioPolicy.CODEC_PRIORITY_DEFAULT,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val channelCount: Int = 0,
    val frameDuration: Int = 0,
    val octetsPerFrame: Int = 0,
    val minOctetsPerFrame: Int = 0,
    val maxOctetsPerFrame: Int = 0,
    val vendorLabel: String? = null,
) {
    // 優先度と能力範囲は再生中の構成に含めず、チャネル数を含む実際の要求値で照合する。
    fun matchesCurrent(current: LeAudioCodecSpec?): Boolean =
        current != null && codecType == current.codecType && sampleRate == current.sampleRate &&
            bitsPerSample == current.bitsPerSample && channelCount == current.channelCount &&
            frameDuration == current.frameDuration && octetsPerFrame == current.octetsPerFrame
}

internal object LeAudioPolicy {
    const val UUID_LE_AUDIO = "0000184e-0000-1000-8000-00805f9b34fb"
    const val UUID_BASS = "0000184f-0000-1000-8000-00805f9b34fb"
    const val CONNECTION_POLICY_FORBIDDEN = 0
    const val CONNECTION_POLICY_ALLOWED = 100
    const val QUALITY_HIGH = 1
    const val DIRECTION_OUT = 1
    const val DIRECTION_IN = 2

    fun maskAudioDirections(disableBluetoothMicActive: Boolean, directions: Int): Int =
        if (disableBluetoothMicActive) directions and DIRECTION_IN.inv() else directions

    fun enforceBroadcastHighQuality(enabled: Boolean, qualities: IntArray): IntArray =
        if (!enabled || qualities.all { it == QUALITY_HIGH }) qualities else IntArray(qualities.size) { QUALITY_HIGH }

    fun vendorCodecLabel(companyId: Int, codecId: Int): String? = when {
        companyId != 0x000a -> null
        codecId == 0x0001 -> "aptX Adaptive LE"
        codecId == 0x0002 -> "aptX Lite"
        else -> null
    }

    fun hasLeAudioUuid(uuidStrings: Iterable<String>) =
        uuidStrings.any { it.equals(UUID_LE_AUDIO, ignoreCase = true) }

    fun hasBassUuid(uuidStrings: Iterable<String>) =
        uuidStrings.any { it.equals(UUID_BASS, ignoreCase = true) }

    fun hasLeAudioOrBassUuid(uuidStrings: Iterable<String>) = uuidStrings.any {
        it.equals(UUID_LE_AUDIO, ignoreCase = true) || it.equals(UUID_BASS, ignoreCase = true)
    }

    fun shouldAllowBySsPolicy(
        leAudioActive: Boolean, stockAllowed: Boolean, uuidStrings: Iterable<String>, currentLeAudioPolicy: Int?,
    ): Boolean {
        if (stockAllowed) return true
        // 保存済みの禁止設定を変更できるのは、ユーザーが明示的に再接続を要求したときだけ。
        if (!leAudioActive || currentLeAudioPolicy == CONNECTION_POLICY_FORBIDDEN) return false
        return hasLeAudioOrBassUuid(uuidStrings)
    }

    // BluetoothLeAudioCodecConfig のビット値。A2DP の番号やマスクとは独立して扱う。
    const val SOURCE_CODEC_TYPE_LC3 = 0
    const val SOURCE_CODEC_TYPE_OPUS = 1
    const val SOURCE_CODEC_TYPE_OPUS_HI_RES = 2
    const val SOURCE_CODEC_TYPE_VENDOR_SPECIFIC = 255
    const val SOURCE_CODEC_TYPE_INVALID = 1_000_000
    const val CODEC_PRIORITY_DISABLED = -1
    const val CODEC_PRIORITY_DEFAULT = 0
    const val CODEC_PRIORITY_HIGHEST = 1_000_000

    const val SAMPLE_RATE_8000 = 1
    const val SAMPLE_RATE_16000 = 4
    const val SAMPLE_RATE_24000 = 16
    const val SAMPLE_RATE_32000 = 32
    const val SAMPLE_RATE_44100 = 64
    const val SAMPLE_RATE_48000 = 128
    const val SAMPLE_RATE_88200 = 256
    const val SAMPLE_RATE_96000 = 512
    const val BITS_PER_SAMPLE_16 = 1
    const val BITS_PER_SAMPLE_24 = 2
    const val BITS_PER_SAMPLE_32 = 8
    const val FRAME_DURATION_7500 = 1
    const val FRAME_DURATION_10000 = 2
    const val FRAME_DURATION_20000 = 4
    const val CHANNEL_COUNT_1 = 1
    const val CHANNEL_COUNT_2 = 2

    const val CODEC_LC3 = SOURCE_CODEC_TYPE_LC3
    const val CODEC_OPUS = SOURCE_CODEC_TYPE_OPUS
    const val CODEC_OPUS_HI_RES = SOURCE_CODEC_TYPE_OPUS_HI_RES
    const val CODEC_VENDOR_SPECIFIC = SOURCE_CODEC_TYPE_VENDOR_SPECIFIC
    const val CODEC_INVALID = SOURCE_CODEC_TYPE_INVALID
    const val FRAME_7500 = FRAME_DURATION_7500
    const val FRAME_10000 = FRAME_DURATION_10000
    const val FRAME_20000 = FRAME_DURATION_20000

    private val opus = listOf(
        LeAudioCodecSpec(CODEC_OPUS, 2001, SAMPLE_RATE_48000, BITS_PER_SAMPLE_16, frameDuration = FRAME_10000),
        LeAudioCodecSpec(CODEC_OPUS_HI_RES, 3001, SAMPLE_RATE_96000, BITS_PER_SAMPLE_24, frameDuration = FRAME_10000),
    )

    fun augmentOffloadCodecList(
        original: List<LeAudioCodecSpec>, enabled: Boolean, unlockOpus: Boolean,
    ): List<LeAudioCodecSpec> {
        if (!enabled || !unlockOpus) return original
        val missing = opus.filter { extra -> original.none { it.codecType == extra.codecType } }
        return if (missing.isEmpty()) original else original + missing
    }

    private val quality = compareBy<LeAudioCodecSpec> {
        when (it.codecType) {
            CODEC_OPUS_HI_RES -> 4
            CODEC_OPUS -> 3
            CODEC_VENDOR_SPECIFIC -> 2
            CODEC_LC3 -> 1
            else -> 0
        }
    }.thenBy { it.sampleRate }.thenBy { it.bitsPerSample }
        .thenBy { maxOf(it.octetsPerFrame, it.maxOctetsPerFrame) }
        .thenBy { it.frameDuration == FRAME_10000 }

    private val latency = compareBy<LeAudioCodecSpec> {
        when (it.frameDuration) {
            FRAME_7500 -> 2
            FRAME_10000 -> 1
            else -> 0
        }
    }.thenBy { it.sampleRate == SAMPLE_RATE_48000 }
        .thenBy { maxOf(it.octetsPerFrame, it.maxOctetsPerFrame) }

    // 能力が複数ビットで通知された場合は、同じ候補の範囲内で要求値を一つに絞る。
    private fun LeAudioCodecSpec.resolve(mode: LeAudioMode, preferredFrame: Int = 0): LeAudioCodecSpec {
        val lowLatency = mode == LeAudioMode.LOW_LATENCY
        val rate = if (lowLatency && sampleRate and SAMPLE_RATE_48000 != 0) SAMPLE_RATE_48000
            else sampleRate.takeHighestOneBit()
        val bits = bitsPerSample.takeHighestOneBit()
        // 左右のイヤホンで別の ASE を使う構成では、各 ASE の 1 チャネルを優先する。
        val channels = channelCount.takeLowestOneBit()
        val frame = when {
            frameDuration and preferredFrame != 0 -> (frameDuration and preferredFrame).takeLowestOneBit()
            lowLatency && frameDuration and FRAME_7500 != 0 -> FRAME_7500
            frameDuration and FRAME_10000 != 0 -> FRAME_10000
            else -> frameDuration.takeLowestOneBit()
        }
        if (rate == sampleRate && bits == bitsPerSample && channels == channelCount && frame == frameDuration) return this
        return copy(sampleRate = rate, bitsPerSample = bits, channelCount = channels, frameDuration = frame)
    }

    // 48 kHz・10 ms のベンダー構成は高音質の出力だけで試す。入力には標準値を使う。
    private fun defaultLc3Octets(sampleRate: Int, frameDuration: Int, mode: LeAudioMode): List<Int> =
        when (sampleRate to frameDuration) {
            SAMPLE_RATE_48000 to FRAME_10000 ->
                if (mode == LeAudioMode.HIGH_QUALITY) listOf(155, 120, 100) else listOf(120, 100)
            SAMPLE_RATE_48000 to FRAME_7500 -> listOf(90, 75)
            SAMPLE_RATE_32000 to FRAME_10000 -> listOf(80)
            SAMPLE_RATE_32000 to FRAME_7500 -> listOf(60)
            SAMPLE_RATE_24000 to FRAME_10000 -> listOf(60)
            SAMPLE_RATE_24000 to FRAME_7500 -> listOf(45)
            SAMPLE_RATE_16000 to FRAME_10000 -> listOf(40)
            SAMPLE_RATE_16000 to FRAME_7500 -> listOf(30)
            else -> emptyList()
        }

    private fun LeAudioCodecSpec.frameOctets(mode: LeAudioMode): List<Int> = when {
        octetsPerFrame > 0 -> listOf(octetsPerFrame)
        maxOctetsPerFrame > 0 -> listOf(maxOctetsPerFrame)
        codecType == CODEC_LC3 -> defaultLc3Octets(sampleRate, frameDuration, mode)
        else -> listOf(0)
    }

    fun selectPreferredOutputs(
        selectable: List<LeAudioCodecSpec>, current: LeAudioCodecSpec?, mode: LeAudioMode, unlockOpus: Boolean,
    ): List<LeAudioCodecSpec> {
        val order = when (mode) {
            LeAudioMode.AUTO -> return emptyList()
            LeAudioMode.HIGH_QUALITY -> quality
            LeAudioMode.LOW_LATENCY -> latency
        }
        val ordered = selectable.filter {
            it.codecType != CODEC_INVALID && (unlockOpus || (it.codecType != CODEC_OPUS && it.codecType != CODEC_OPUS_HI_RES))
        }.map { it.resolve(mode) }.filter {
            // 能力のビット列を単一のレートに解決した後で、低遅延時の下限を適用する。
            mode != LeAudioMode.LOW_LATENCY || current == null || current.sampleRate <= 0 ||
                it.sampleRate >= current.sampleRate
        }.sortedWith(order.reversed())
        return buildList {
            for (spec in ordered) {
                for (octets in spec.frameOctets(mode)) {
                    val target = spec.copy(priority = CODEC_PRIORITY_HIGHEST, octetsPerFrame = octets)
                    // 現在の構成に達したら、それ自身もそれより低い候補も送らない。
                    if (target.matchesCurrent(current)) return@buildList
                    if (none { target.matchesCurrent(it) }) add(target)
                }
            }
        }
    }

    fun selectPreferredOutput(
        selectable: List<LeAudioCodecSpec>, current: LeAudioCodecSpec?, mode: LeAudioMode, unlockOpus: Boolean,
    ): LeAudioCodecSpec? = selectPreferredOutputs(selectable, current, mode, unlockOpus).firstOrNull()

    fun selectMatchingInput(
        selectableInput: List<LeAudioCodecSpec>, currentInput: LeAudioCodecSpec?, targetOutput: LeAudioCodecSpec,
    ): LeAudioCodecSpec {
        // マイクの候補がない場合もサービスが検証する入出力の型を一致させる。
        val type = targetOutput.codecType
        val input = selectableInput.filter { it.codecType == type }
            .maxWithOrNull(compareBy<LeAudioCodecSpec> { it.frameDuration and targetOutput.frameDuration != 0 }
                .thenBy { it.sampleRate.takeHighestOneBit() }.thenBy { it.priority })
            ?: currentInput?.takeIf { it.codecType == type }
            ?: LeAudioCodecSpec(codecType = type)
        // 入力には出力のモードを適用せず、フレーム長だけを合わせる。
        val resolved = input.resolve(LeAudioMode.AUTO, targetOutput.frameDuration)
        val octets = if (type == CODEC_LC3) resolved.frameOctets(LeAudioMode.AUTO).firstOrNull() ?: 0
            else resolved.octetsPerFrame
        // 入力だけでも優先度が -1 だとネイティブが入出力の設定を消去する。
        return resolved.copy(priority = maxOf(resolved.priority, CODEC_PRIORITY_DEFAULT), octetsPerFrame = octets)
    }

    fun clearPreferenceSpec(current: LeAudioCodecSpec?, fallbackCodecType: Int = CODEC_LC3) =
        LeAudioCodecSpec(current?.codecType?.takeIf { it != CODEC_INVALID } ?: fallbackCodecType,
            priority = CODEC_PRIORITY_DISABLED)

    fun estimateBitrateKbps(spec: LeAudioCodecSpec): Int? {
        if (spec.octetsPerFrame <= 0) return null
        val micros = when (spec.frameDuration) {
            FRAME_7500 -> 7500
            FRAME_10000 -> 10000
            FRAME_20000 -> 20000
            else -> return null
        }
        // 片チャネルの値。フレームあたりのバイト数をビットに換算して四捨五入する。
        return ((spec.octetsPerFrame * 8000L + micros / 2) / micros).toInt()
    }

    private fun codecName(type: Int) = when (type) {
        CODEC_LC3 -> "LC3"
        CODEC_OPUS -> "Opus"
        CODEC_OPUS_HI_RES -> "Opus Hi-Res"
        CODEC_VENDOR_SPECIFIC -> "Vendor"
        CODEC_INVALID -> "Invalid"
        else -> "#$type"
    }

    fun formatCodecShort(spec: LeAudioCodecSpec?): String {
        if (spec == null) return "-"
        val rate = when (spec.sampleRate) {
            SAMPLE_RATE_8000 -> "8k"
            SAMPLE_RATE_16000 -> "16k"
            SAMPLE_RATE_24000 -> "24k"
            SAMPLE_RATE_32000 -> "32k"
            SAMPLE_RATE_44100 -> "44.1k"
            SAMPLE_RATE_48000 -> "48k"
            SAMPLE_RATE_88200 -> "88.2k"
            SAMPLE_RATE_96000 -> "96k"
            else -> null
        }
        val bits = when (spec.bitsPerSample) {
            BITS_PER_SAMPLE_16 -> "16b"
            BITS_PER_SAMPLE_24 -> "24b"
            BITS_PER_SAMPLE_32 -> "32b"
            else -> null
        }
        val duration = when (spec.frameDuration) {
            FRAME_7500 -> "7.5ms"
            FRAME_10000 -> "10ms"
            FRAME_20000 -> "20ms"
            else -> null
        }
        val bytes = when {
            spec.octetsPerFrame > 0 -> "${spec.octetsPerFrame}B" +
                (estimateBitrateKbps(spec)?.let { "(${it}kbps)" } ?: "")
            spec.maxOctetsPerFrame > 0 -> "${spec.minOctetsPerFrame}-${spec.maxOctetsPerFrame}B"
            else -> null
        }
        return listOfNotNull(spec.vendorLabel ?: codecName(spec.codecType), rate, bits, duration, bytes).joinToString("/")
    }

    fun formatCodecDetailed(spec: LeAudioCodecSpec?): String {
        if (spec == null) return "-"
        return buildString {
            append(formatCodecShort(spec))
            append(" type=${spec.codecType} priority=${spec.priority} rate=${spec.sampleRate} bits=${spec.bitsPerSample}")
            append(" ch=${spec.channelCount} frame=${spec.frameDuration} octets=${spec.octetsPerFrame}")
            if (spec.minOctetsPerFrame != 0 || spec.maxOctetsPerFrame != 0) {
                append(" min-max=${spec.minOctetsPerFrame}-${spec.maxOctetsPerFrame}")
            }
        }
    }

    fun formatStateSummary(
        status: String, groupId: Int?, output: LeAudioCodecSpec?, selectable: List<LeAudioCodecSpec>,
        mode: LeAudioMode, inGame: Boolean?, active: Boolean, input: LeAudioCodecSpec? = null,
        offloadTypes: List<Int>? = null, policyBypass: Boolean? = null, probeState: String? = null,
        auracast: Boolean? = null, codecExt: Boolean? = null, btMicOff: Boolean = false,
    ) = buildString {
        append("$status;group=${groupId ?: "-"};out=${formatCodecShort(output)}")
        append(";sel=").append(selectable.joinToString(",", limit = 6, transform = ::formatCodecShort).ifEmpty { "-" })
        append(";mode=$mode;ingame=${inGame ?: "?"};active=$active;in=${formatCodecShort(input)}")
        if (auracast != null) append(";auracast=$auracast")
        if (codecExt != null) append(";codecExt=$codecExt")
        if (btMicOff) append(";btMicOff=true")
        if (offloadTypes != null) {
            append(";offload=").append(offloadTypes.distinct().joinToString(",", transform = ::codecName).ifEmpty { "-" })
        }
        if (policyBypass != null) append(";policy=").append(if (policyBypass) "unlocked" else "stock")
        if (!probeState.isNullOrEmpty()) append(";probe=").append(probeState)
    }
}
