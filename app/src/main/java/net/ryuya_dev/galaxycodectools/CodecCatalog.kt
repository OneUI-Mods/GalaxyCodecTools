package net.ryuya_dev.galaxycodectools

internal enum class Category { UNLOCKABLE, STOCK_ENHANCEABLE, UNSUPPORTED }
internal enum class CodecState { UNLOCKED_ADSP, UNLOCKED_SW, ACTIVE_ADSP, ACTIVE_SW, DISABLED, UNSUPPORTED }

internal data class CodecEntry(
    val name: String,
    val index: Int?,
    val category: Category,
    val bitrate: String,
    val sampleRate: String,
    val depth: String,
    val path: String,
    val stock: Int,
    val change: Int,
) {
    val specs get() = "$bitrate kbps  ·  $sampleRate kHz  ·  $depth bit\n$path"
}

internal data class CodecEvidence(
    val supported: Set<Int>,
    val priorities: Map<Int, Int>,
    val offloaded: Set<Int>,
) {
    companion object {
        fun from(snapshot: Snapshot): CodecEvidence {
            fun pairs(text: String) = text.split(',').mapNotNull {
                val key = it.substringBefore('=').toIntOrNull() ?: return@mapNotNull null
                key to it.substringAfter('=', "")
            }
            fun priorities(text: String) = pairs(text).mapNotNull { (key, value) ->
                value.toIntOrNull()?.let { key to it }
            }.toMap()
            return CodecEvidence(
                pairs(snapshot.supportedCodecTypes).map { it.first }.toSet(),
                priorities(snapshot.prioritiesSummary),
                priorities(snapshot.offloadingSummary).filterValues { it > 0 }.keys,
            )
        }
    }
}

private fun sinkHits(status: String, key: String): Long =
    status.split(';').firstOrNull { it.startsWith("$key=") }
        ?.substringAfter('=')?.toLongOrNull() ?: -1L

internal fun sinkOpusHits(status: String) = sinkHits(status, "sink_opus_hits")
internal fun sinkAacHits(status: String) = sinkHits(status, "sink_aac_hits")

internal object CodecCatalog {
    // 送信側の優先度やオフロード対象とは別に、今回の受信初期化で確認した種類を示す。
    fun sinkCodecs(report: Snapshot): List<String> {
        if (report.sinkMode != true) return emptyList()
        // 旧版の報告には受信判定フックの項目がないため、従来どおり初期化時の実績を使う。
        val status = report.status
        val sinkSupported = status["sink_supported"]
        val opus = (sinkSupported == null || sinkSupported == "1") &&
            report.sinkOpusBaseline >= 0 && sinkOpusHits(report.nativeStatus) > report.sinkOpusBaseline
        val aac = sinkSupported == "1" && status["sink_decoder"] == "1" &&
            report.sinkAacBaseline >= 0 && sinkAacHits(report.nativeStatus) > report.sinkAacBaseline
        return buildList {
            add("SBC")
            if (aac) add("AAC")
            if (opus) add("Opus")
        }
    }

    val entries = listOf(
        CodecEntry("SBC", 0, Category.STOCK_ENHANCEABLE, "328", "44.1 / 48", "16", "ADSP / SW",
            R.string.stock_sbc, R.string.change_sbc),
        CodecEntry("AAC", 1, Category.STOCK_ENHANCEABLE, "256", "44.1 / 48", "16", "SW / ADSP",
            R.string.stock_aac, R.string.change_aac),
        CodecEntry("aptX", 2, Category.STOCK_ENHANCEABLE, "352 / 384", "44.1 / 48", "16", "ADSP / SW",
            R.string.stock_aptx, R.string.change_aptx),
        CodecEntry("aptX HD", 3, Category.UNLOCKABLE, "576", "48", "24", "SW / ADSP",
            R.string.stock_hd, R.string.change_hd),
        CodecEntry("LDAC", 4, Category.STOCK_ENHANCEABLE, "330 / 660 / 990", "96", "24 / 32", "SW / ADSP",
            R.string.stock_ldac, R.string.change_ldac),
        CodecEntry("LHDC v5", 7, Category.UNLOCKABLE, "400 / 560 / 900", "96", "24", "SW",
            R.string.stock_lhdc, R.string.change_lhdc),
        CodecEntry("Opus", 6, Category.UNLOCKABLE, "128", "48", "16", "SW",
            R.string.stock_opus, R.string.change_opus),
        CodecEntry("SSC / SSC UHQ", 8, Category.STOCK_ENHANCEABLE, "88–512¹", "48 / 96", "24", "ADSP / SW",
            R.string.stock_ssc, R.string.change_ssc),
        CodecEntry("aptX Adaptive", null, Category.UNSUPPORTED, "276–420", "48 / 96", "24", "HAL v2",
            R.string.stock_adaptive, R.string.change_adaptive),
        CodecEntry("aptX Lossless", null, Category.UNSUPPORTED, "1000", "44.1", "16", "HAL v2",
            R.string.stock_lossless, R.string.change_lossless),
    )

    fun sourceCodecs(report: Snapshot): List<String> {
        val evidence = CodecEvidence.from(report)
        return entries.mapNotNull { entry ->
            when (state(entry, evidence)) {
                CodecState.DISABLED, CodecState.UNSUPPORTED -> null
                else -> entry.name
            }
        }
    }

    fun state(entry: CodecEntry, evidence: CodecEvidence): CodecState {
        val index = entry.index ?: return CodecState.UNSUPPORTED
        val active = if (index == 8) listOf(8, 9) else listOf(index)
        val matches = active.filter { it in evidence.supported && (evidence.priorities[it] ?: -1) > 0 }
        if (matches.isEmpty()) return CodecState.DISABLED
        val adsp = matches.any { it in evidence.offloaded }
        return when (entry.category) {
            Category.UNLOCKABLE -> if (adsp) CodecState.UNLOCKED_ADSP else CodecState.UNLOCKED_SW
            Category.STOCK_ENHANCEABLE -> if (adsp) CodecState.ACTIVE_ADSP else CodecState.ACTIVE_SW
            Category.UNSUPPORTED -> CodecState.UNSUPPORTED
        }
    }
}
