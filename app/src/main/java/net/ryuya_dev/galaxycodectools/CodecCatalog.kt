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
    fun specs(formatLimit: (String) -> String): String {
        val rate = if (bitrate.startsWith("up to ")) formatLimit(bitrate.removePrefix("up to ")) else bitrate
        return "$rate kbps  ·  $sampleRate kHz  ·  $depth bit\n$path"
    }
}

internal data class CodecEvidence(
    val supported: Set<Int>,
    val priorities: Map<Int, Int>,
    val offloaded: Set<Int>,
) {
    companion object {
        fun from(snapshot: Snapshot): CodecEvidence {
            // 表示用の番号だけを揃え、旧版の SSC を LHDCv5 の利用実績に数えない。
            val status = snapshot.status
            val legacy = if ("gates" in status) !CodecPolicy.hasLhdcv5Gate(snapshot.nativeStatus)
                else snapshot.supportedCodecTypes.split(',').any {
                    it.startsWith("7=") && SettingsCodecListPolicy.codecIndex(-1, it.substringAfter('=')) == 8
                }
            fun pairs(text: String) = text.split(',').mapNotNull {
                val key = it.substringBefore('=').toIntOrNull() ?: return@mapNotNull null
                val displayIndex = if (legacy && key in 7..8) key + 1 else key
                displayIndex to it.substringAfter('=', "")
            }
            fun priorities(text: String) = pairs(text).mapNotNull { (key, value) ->
                value.toIntOrNull()?.let { key to it }
            }.toMap()
            val supported = pairs(snapshot.supportedCodecTypes).filter { (index, name) ->
                (index != 5 || SettingsCodecListPolicy.codecIndex(-1, name) == 5) &&
                    (index != 10 || SettingsCodecListPolicy.codecIndex(-1, name) == 10)
            }.map { it.first }.toSet()
            val priority = priorities(snapshot.prioritiesSummary)
            val offloaded = priorities(snapshot.offloadingSummary).filterValues { it > 0 }.keys
            return CodecEvidence(supported, priority, offloaded)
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
        CodecEntry("aptX Low Latency", 10, Category.UNLOCKABLE, "352 / 384", "44.1 / 48", "16", "SW (Experimental)",
            R.string.stock_aptx_ll, R.string.change_aptx_ll),
        CodecEntry("aptX HD", 3, Category.UNLOCKABLE, "576", "48", "24", "SW / ADSP",
            R.string.stock_hd, R.string.change_hd),
        CodecEntry("LDAC", 4, Category.STOCK_ENHANCEABLE, "330 / 660 / 990",
            "44.1 / 48 / 88.2 / 96", "16 / 24 / 32", "SW / ADSP",
            R.string.stock_ldac, R.string.change_ldac),
        CodecEntry("LHDC v5", 7, Category.UNLOCKABLE, "400 / 560 / 900", "96", "24", "SW",
            R.string.stock_lhdc, R.string.change_lhdc),
        CodecEntry("Opus", 6, Category.UNLOCKABLE, "128", "48", "16", "SW",
            R.string.stock_opus, R.string.change_opus),
        CodecEntry("SSC / SSC UHQ", 8, Category.STOCK_ENHANCEABLE, "88–512¹", "48 / 96", "24", "ADSP / SW",
            R.string.stock_ssc, R.string.change_ssc),
        CodecEntry("aptX Adaptive", 5, Category.UNLOCKABLE, "276–420", "44.1 / 48 / 96", "24", "ADSP (Companion) · HQ / LL (48 kHz)",
            R.string.stock_adaptive, R.string.change_adaptive),
        CodecEntry("aptX Lossless", null, Category.UNLOCKABLE, "up to 1200", "44.1", "24", "ADSP + QHS (opt-in)",
            R.string.stock_lossless, R.string.change_lossless),
    )
    val categories = entries.map { it.category }.toSet()

    fun sourceCodecs(
        report: Snapshot,
        qhsActive: Boolean = SnapdragonGuard.qhsNvmActive(SnapdragonGuard.reportProperties(report.properties)),
    ): List<String> {
        val evidence = CodecEvidence.from(report)
        return entries.mapNotNull { entry ->
            when (state(entry, evidence, qhsActive)) {
                CodecState.DISABLED, CodecState.UNSUPPORTED -> null
                else -> entry.name
            }
        }
    }

    fun state(entry: CodecEntry, evidence: CodecEvidence, qhsActive: Boolean = false): CodecState {
        // Lossless は独立した優先度を持たず、Adaptive の送信・ADSP 実績を共有する。
        val index = entry.index ?: when {
            entry.name != "aptX Lossless" -> return CodecState.UNSUPPORTED
            !qhsActive -> return CodecState.DISABLED
            else -> 5
        }
        val active = if (index == 8) listOf(8, 9) else listOf(index)
        val matches = active.filter { it in evidence.supported && (evidence.priorities[it] ?: -1) > 0 }
        if (matches.isEmpty()) return CodecState.DISABLED
        val adsp = index != 10 && matches.any { it in evidence.offloaded }
        if (index == 5 && !adsp) return CodecState.DISABLED
        return when (entry.category) {
            Category.UNLOCKABLE -> if (adsp) CodecState.UNLOCKED_ADSP else CodecState.UNLOCKED_SW
            Category.STOCK_ENHANCEABLE -> if (adsp) CodecState.ACTIVE_ADSP else CodecState.ACTIVE_SW
            Category.UNSUPPORTED -> CodecState.UNSUPPORTED
        }
    }
}
