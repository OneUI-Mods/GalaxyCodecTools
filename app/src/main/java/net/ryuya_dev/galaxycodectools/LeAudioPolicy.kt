package net.ryuya_dev.galaxycodectools

internal enum class LeAudioMode { AUTO, HIGH_QUALITY, LOW_LATENCY }

internal data class LeAudioCodecSpec(
    val codecType: Int,
    val priority: Int = 0,
    val sampleRate: Int = 0,
    val bitsPerSample: Int = 0,
    val channelCount: Int = 0,
    val frameDuration: Int = 0,
    val octetsPerFrame: Int = 0,
    val minOctetsPerFrame: Int = 0,
    val maxOctetsPerFrame: Int = 0,
)

internal object LeAudioPolicy {
    // BluetoothLeAudioCodecConfig のビット値。A2DP の番号やマスクとは独立して扱う。
    const val SOURCE_CODEC_TYPE_LC3 = 0
    const val SOURCE_CODEC_TYPE_OPUS = 1
    const val SOURCE_CODEC_TYPE_OPUS_HI_RES = 2
    const val SOURCE_CODEC_TYPE_VENDOR_SPECIFIC = 255
    const val SOURCE_CODEC_TYPE_INVALID = 1_000_000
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
    private fun LeAudioCodecSpec.resolve(mode: LeAudioMode): LeAudioCodecSpec {
        val lowLatency = mode == LeAudioMode.LOW_LATENCY
        val rate = if (lowLatency && sampleRate and SAMPLE_RATE_48000 != 0) SAMPLE_RATE_48000
            else sampleRate.takeHighestOneBit()
        val bits = bitsPerSample.takeHighestOneBit()
        val frame = when {
            lowLatency && frameDuration and FRAME_7500 != 0 -> FRAME_7500
            frameDuration and FRAME_10000 != 0 -> FRAME_10000
            else -> frameDuration.takeLowestOneBit()
        }
        if (rate == sampleRate && bits == bitsPerSample && frame == frameDuration) return this
        return copy(sampleRate = rate, bitsPerSample = bits, frameDuration = frame)
    }

    fun selectPreferredOutput(
        selectable: List<LeAudioCodecSpec>, current: LeAudioCodecSpec?, mode: LeAudioMode, unlockOpus: Boolean,
    ): LeAudioCodecSpec? {
        val order = when (mode) {
            LeAudioMode.AUTO -> return null
            LeAudioMode.HIGH_QUALITY -> quality
            LeAudioMode.LOW_LATENCY -> latency
        }
        val selected = selectable.asSequence().filter {
            it.codecType != CODEC_INVALID && (unlockOpus || (it.codecType != CODEC_OPUS && it.codecType != CODEC_OPUS_HI_RES))
        }.map { it.resolve(mode) }.maxWithOrNull(order) ?: return null
        val target = selected.copy(
            priority = CODEC_PRIORITY_HIGHEST,
            octetsPerFrame = selected.octetsPerFrame.takeIf { it > 0 } ?: selected.maxOctetsPerFrame,
        )
        // 優先度や能力範囲の違いだけでは再構成しない。
        return target.takeUnless {
            current != null && current.codecType == it.codecType && current.sampleRate == it.sampleRate &&
                current.bitsPerSample == it.bitsPerSample && current.frameDuration == it.frameDuration &&
                current.octetsPerFrame == it.octetsPerFrame
        }
    }

    fun selectMatchingInput(
        selectableInput: List<LeAudioCodecSpec>, currentInput: LeAudioCodecSpec?, targetOutput: LeAudioCodecSpec,
    ): LeAudioCodecSpec {
        // マイクの候補がない場合もサービスが検証する入出力の型を一致させる。
        val type = targetOutput.codecType
        return selectableInput.filter { it.codecType == type }
            .maxWithOrNull(compareBy<LeAudioCodecSpec> { it.sampleRate.takeHighestOneBit() }.thenBy { it.priority })
            ?: currentInput?.takeIf { it.codecType == type }
            ?: LeAudioCodecSpec(codecType = type)
    }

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
        return listOfNotNull(codecName(spec.codecType), rate, bits, duration, bytes).joinToString("/")
    }

    fun formatStateSummary(
        status: String, groupId: Int?, output: LeAudioCodecSpec?, selectable: List<LeAudioCodecSpec>,
        mode: LeAudioMode, inGame: Boolean?, active: Boolean, input: LeAudioCodecSpec? = null,
        offloadTypes: List<Int>? = null,
    ) = buildString {
        append("$status;group=${groupId ?: "-"};out=${formatCodecShort(output)}")
        append(";sel=").append(selectable.joinToString(",", limit = 6, transform = ::formatCodecShort).ifEmpty { "-" })
        append(";mode=$mode;ingame=${inGame ?: "?"};active=$active;in=${formatCodecShort(input)}")
        if (offloadTypes != null) {
            append(";offload=").append(offloadTypes.distinct().joinToString(",", transform = ::codecName).ifEmpty { "-" })
        }
    }
}

internal class LeAudioPreferenceAttempts {
    private val targets = mutableMapOf<Int, LeAudioCodecSpec>()

    @Synchronized fun request(groupId: Int, targetOutput: LeAudioCodecSpec): Boolean {
        if (targets[groupId] == targetOutput) return false
        targets[groupId] = targetOutput
        return true
    }

    @Synchronized fun reset(groupId: Int? = null) {
        if (groupId == null) targets.clear() else targets.remove(groupId)
    }
}
