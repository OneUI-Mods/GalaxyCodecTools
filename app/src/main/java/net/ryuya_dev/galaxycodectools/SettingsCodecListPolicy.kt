package net.ryuya_dev.galaxycodectools

internal data class CodecOption(
    val codecId: Long,
    val name: String,
    val selectable: Boolean,
    val active: Boolean,
)

internal data class CodecDialogPlan(
    val entries: List<String>,
    val entryValues: List<String>,
    val enabled: List<Boolean>,
    val activeValue: String?,
    val summary: String?,
)

internal object SettingsCodecListPolicy {
    private const val CODEC_ID_SBC = 0L
    private const val CODEC_ID_AAC = 2L
    private const val CODEC_ID_APTX = 16797695L
    private const val CODEC_ID_APTX_HD = 604035071L
    const val CODEC_ID_APTX_LL = 0x02000AFFL
    const val CODEC_ID_APTX_ADAPTIVE = 0xAD00D7FFL
    const val CODEC_ID_SONY_LDAC = 2852204031L
    private const val CODEC_ID_LDAC = -1442763265L
    const val CODEC_ID_LHDCV5 = 327307049727L
    private const val CODEC_ID_OPUS = 16834815L

    private val legacy = mapOf(
        0 to (CODEC_ID_SBC to "SBC"), 1 to (CODEC_ID_AAC to "AAC"),
        2 to (CODEC_ID_APTX to "aptX"), 3 to (CODEC_ID_APTX_HD to "aptX HD"),
        10 to (CODEC_ID_APTX_LL to "aptX LL"),
        5 to (CODEC_ID_APTX_ADAPTIVE to "aptX Adaptive"),
        4 to (CODEC_ID_SONY_LDAC to "LDAC"), 6 to (CODEC_ID_OPUS to "Opus"),
        11 to (CODEC_ID_LHDCV5 to "LHDC V5"),
        7 to (CODEC_ID_LHDCV5 to "LHDCv5"), 8 to (4345329151L to "SSC"),
    )

    fun legacyOption(index: Int) = legacy[index]

    // 設定画面のロケール表記（言語コード単体・BCP 47 タグの両方）から「非対応」接尾辞を返す。
    fun unsupportedSuffix(language: String?): String {
        val normalized = language?.trim()?.replace('_', '-')?.lowercase() ?: return "(Unsupported)"
        val parts = normalized.split('-').filter { it.isNotEmpty() }
        val primary = parts.firstOrNull() ?: return "(Unsupported)"
        return when (primary) {
            "ja" -> "（非対応）"
            "zh" -> if (parts.any { it == "hant" || it == "tw" || it == "hk" || it == "mo" }) {
                "（不支援）"
            } else {
                "（不支持）"
            }
            "ko" -> "(미지원)"
            "ru" -> "(Не поддерживается)"
            "pt" -> "(Não compatível)"
            "in", "id" -> "(Tidak didukung)"
            "tr" -> "(Desteklenmiyor)"
            "es" -> "(No compatible)"
            else -> "(Unsupported)"
        }
    }

    // LDAC の既知の表現だけを同一視し、ベンダー独自の上位ビットは残す。
    fun comparisonId(id: Long) = if (id == CODEC_ID_LDAC) CODEC_ID_SONY_LDAC else id

    fun codecIndex(id: Long, name: String, lhdcV5Sw: Boolean = false): Int {
        if (id == CODEC_ID_LHDCV5) return if (lhdcV5Sw) 11 else 7
        if (comparisonId(id) == CODEC_ID_SONY_LDAC) return 4
        val normalized = name.uppercase().filterNot { it.isWhitespace() }
        if (normalized == "LHDCV5" || normalized == "LHDC-V5") return if (lhdcV5Sw) 11 else 7
        if (normalized == "APTX-ADAPTIVE" || normalized == "APTXADAPTIVE") return 5
        if (normalized == "APTX-LL" || normalized == "APTXLL" || normalized == "APTXLOWLATENCY") return 10
        if (normalized == "SSCUHQ" || normalized == "SSC_UHQ") return 9
        return legacy.entries.firstOrNull { it.value.first == id }?.key ?: when (normalized) {
            "SSC", "SAMSUNGSCALABLE", "SAMSUNGSEAMLESS", "SAMSUNGSCALABLECODEC",
            "SAMSUNGSEAMLESSCODEC", "SCALABLE" -> 8
            else -> -1
        }
    }

    private fun rank(option: CodecOption) = when (comparisonId(option.codecId)) {
        CODEC_ID_SBC -> 0
        CODEC_ID_AAC -> 1
        CODEC_ID_APTX -> 2
        CODEC_ID_APTX_LL -> 3
        CODEC_ID_APTX_HD -> 4
        CODEC_ID_APTX_ADAPTIVE -> 5
        CODEC_ID_SONY_LDAC -> 6
        CODEC_ID_LHDCV5 -> 7
        CODEC_ID_OPUS -> 8
        else -> {
            val name = option.name.uppercase()
            if ("SSC" in name || "SCALABLE" in name || "SEAMLESS" in name) 9 else 10
        }
    }

    fun buildPlan(
        localCodecs: List<Pair<Long, String>>,
        selectableCodecIds: Set<Long>,
        activeCodec: Pair<Long, String>?,
        hdAudioEnabled: Boolean,
        deviceConnected: Boolean,
        unsupportedSuffix: String,
    ): CodecDialogPlan {
        // 端末側の一覧を基準にし、受信側の能力は選択可否にだけ反映する。
        val selectable = selectableCodecIds.mapTo(mutableSetOf(), ::comparisonId)
        val activeId = activeCodec?.first?.let(::comparisonId)
        val options = localCodecs.distinctBy { comparisonId(it.first) }.map { (id, name) ->
            CodecOption(
                codecId = id,
                name = name,
                selectable = deviceConnected && comparisonId(id) in selectable && (hdAudioEnabled || id == CODEC_ID_SBC),
                active = deviceConnected && comparisonId(id) == activeId,
            )
        }.sortedWith(compareBy(::rank, CodecOption::codecId))
        val active = options.firstOrNull { it.active }
        return CodecDialogPlan(
            entries = options.map {
                if (deviceConnected && !it.selectable && unsupportedSuffix.isNotEmpty()) {
                    "${it.name} $unsupportedSuffix"
                } else it.name
            },
            entryValues = options.map { it.codecId.toString() },
            enabled = options.map { it.selectable },
            activeValue = active?.codecId?.toString(),
            summary = if (active != null) activeCodec?.second else null,
        )
    }
}
