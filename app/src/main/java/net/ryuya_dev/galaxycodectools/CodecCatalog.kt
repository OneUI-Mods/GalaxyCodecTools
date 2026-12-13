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
    val losslessReady: Boolean = false,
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
                index != 5 || SettingsCodecListPolicy.codecIndex(-1, name) == 5
            }.map { it.first }.toSet()
            val priority = priorities(snapshot.prioritiesSummary)
            val offloaded = priorities(snapshot.offloadingSummary).filterValues { it > 0 }.keys
            val r22 = snapshot.properties.lineSequence().any { it == "${SnapdragonGuard.APTX_R22}=true" } ||
                status["aptx_ad_rate"] == "44100" || (status["aptx_ad_lossless_hits"]?.toLongOrNull() ?: 0L) > 0
            return CodecEvidence(supported, priority, offloaded,
                losslessReady = r22 && 5 in supported && 5 in offloaded && (priority[5] ?: 0) > 0)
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
        CodecEntry("aptX Adaptive", 5, Category.UNLOCKABLE, "276–420", "48 / 96", "24", "ADSP (Companion)",
            R.string.stock_adaptive, R.string.change_adaptive),
        // Lossless は Adaptive と優先度を共有するため、個別の設定欄は作らない。
        CodecEntry("aptX Lossless", null, Category.UNLOCKABLE, "up to 1200", "44.1", "24", "ADSP (Companion R2.2)",
            R.string.stock_lossless, R.string.change_lossless),
    )
    val categories = entries.map { it.category }.toSet()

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
        if (entry.index == null && entry.category == Category.UNLOCKABLE)
            return if (evidence.losslessReady) CodecState.UNLOCKED_ADSP else CodecState.DISABLED
        val index = entry.index ?: return CodecState.UNSUPPORTED
        val active = if (index == 8) listOf(8, 9) else listOf(index)
        val matches = active.filter { it in evidence.supported && (evidence.priorities[it] ?: -1) > 0 }
        if (matches.isEmpty()) return CodecState.DISABLED
        val adsp = matches.any { it in evidence.offloaded }
        if (index == 5 && !adsp) return CodecState.DISABLED
        return when (entry.category) {
            Category.UNLOCKABLE -> if (adsp) CodecState.UNLOCKED_ADSP else CodecState.UNLOCKED_SW
            Category.STOCK_ENHANCEABLE -> if (adsp) CodecState.ACTIVE_ADSP else CodecState.ACTIVE_SW
            Category.UNSUPPORTED -> CodecState.UNSUPPORTED
        }
    }
}
