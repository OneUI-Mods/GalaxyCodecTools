package net.ryuya_dev.galaxycodectools

internal enum class Category { UNLOCKABLE, STOCK_ENHANCEABLE, UNSUPPORTED }
internal enum class CodecDomain { A2DP, LE_AUDIO, HFP }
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
    val domain: CodecDomain = CodecDomain.A2DP,
) {
    fun specs(formatLimit: (String) -> String): String {
        val value = bitrate.removeSuffix(" / ch")
        val rate = value.split(" / ").joinToString(" / ") {
            if (it.startsWith("up to ")) formatLimit(it.removePrefix("up to ")) else it
        }
        val unit = when {
            value == "—" || value == "ABR" -> ""
            bitrate.endsWith(" / ch") -> " kbps / ch"
            else -> " kbps"
        }
        return "$rate$unit  ·  $sampleRate kHz  ·  $depth bit\n$path"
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
                val value = it.substringAfter('=', "")
                val displayIndex = when {
                    legacy && key == 7 && SettingsCodecListPolicy.codecIndex(-1, value, true) == 11 -> 11
                    legacy && key in 7..8 -> key + 1
                    else -> key
                }
                displayIndex to value
            }
            fun priorities(text: String) = pairs(text).mapNotNull { (key, value) ->
                value.toIntOrNull()?.let { key to it }
            }.toMap()
            val supported = pairs(snapshot.supportedCodecTypes).filter { (index, name) ->
                (index != 5 || SettingsCodecListPolicy.codecIndex(-1, name) == 5) &&
                    (index != 10 || SettingsCodecListPolicy.codecIndex(-1, name) == 10) &&
                    (index != 11 || (legacy && SettingsCodecListPolicy.codecIndex(-1, name, true) == 11))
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
    private const val APTX_LOSSLESS = "aptX Lossless"
    private const val LE_LC3 = "LC3 (LE Audio)"
    private const val LE_OPUS = "Opus / Opus Hi-Res (LE Audio)"
    private const val AURACAST = "Auracast (Broadcast)"
    private const val LE_APTX = "aptX Adaptive LE / aptX Lite"
    private const val HFP_LC3 = "HFP LC3-SWB"
    private const val APTX_VOICE = "aptX Voice"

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
        CodecEntry("SBC", 0, Category.STOCK_ENHANCEABLE, "328 / up to 648 (XQ)", "44.1 / 48", "16", "ADSP / SW",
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
        CodecEntry(APTX_LOSSLESS, null, Category.UNLOCKABLE, "up to 1200", "44.1", "24", "ADSP + QHS (opt-in)",
            R.string.stock_lossless, R.string.change_lossless),
        CodecEntry(LE_LC3, null, Category.STOCK_ENHANCEABLE, "64–124 / ch", "16 / 24 / 32 / 48", "16 / 24",
            "ADSP · LE Audio", R.string.stock_le_lc3, R.string.change_le_lc3, CodecDomain.LE_AUDIO),
        CodecEntry(LE_OPUS, null, Category.UNLOCKABLE, "up to 256", "48 / 96", "16 / 24",
            "ADSP · LE Audio (opt-in)", R.string.stock_le_opus, R.string.change_le_opus, CodecDomain.LE_AUDIO),
        CodecEntry(AURACAST, null, Category.STOCK_ENHANCEABLE, "up to 96 / ch", "24 / 48", "16 / 24",
            "ADSP · LE Audio Broadcast", R.string.stock_auracast, R.string.change_auracast, CodecDomain.LE_AUDIO),
        CodecEntry(LE_APTX, null, Category.UNLOCKABLE, "ABR", "48 / 96", "24",
            "HAL / ADSP · Experimental", R.string.stock_le_aptx, R.string.change_le_aptx, CodecDomain.LE_AUDIO),
        CodecEntry("LC3Q", null, Category.UNSUPPORTED, "—", "48", "16 / 24",
            "ADSP decoder only", R.string.stock_lc3q, R.string.reason_lc3q, CodecDomain.LE_AUDIO),
        CodecEntry(HFP_LC3, null, Category.UNLOCKABLE, "64", "32", "16",
            "ADSP / Controller · HFP SWB", R.string.stock_hfp_lc3, R.string.change_hfp_lc3, CodecDomain.HFP),
        CodecEntry(APTX_VOICE, null, Category.UNLOCKABLE, "64", "32", "16",
            "ADSP · HFP SWB (Qualcomm)", R.string.stock_aptx_voice, R.string.change_aptx_voice, CodecDomain.HFP),
    )
    val categories = entries.map { it.category }.toSet()

    fun sourceCodecs(
        report: Snapshot,
        props: Map<String, String> = report.reportedProperties,
    ): List<String> {
        return entries.mapNotNull { entry ->
            if (entry.domain != CodecDomain.A2DP) return@mapNotNull null
            when (state(entry, report, props)) {
                CodecState.DISABLED, CodecState.UNSUPPORTED -> null
                else -> entry.name
            }
        }
    }

    fun waiting(domain: CodecDomain, report: Snapshot): Boolean = when (domain) {
        CodecDomain.A2DP -> report.prioritiesSummary.isBlank() || report.supportedCodecTypes.isBlank()
        CodecDomain.LE_AUDIO -> report.leAudioState.isBlank()
        CodecDomain.HFP -> report.hfpState.isBlank()
    }

    fun state(
        entry: CodecEntry, report: Snapshot,
        props: Map<String, String> = report.reportedProperties,
    ): CodecState {
        val fields = when (entry.domain) {
            CodecDomain.A2DP -> {
                // 古い報告に残った優先度とオフロード実績だけで解放済みと表示しない。
                if ((entry.index == 5 || entry.name == APTX_LOSSLESS) &&
                    !SnapdragonGuard.hasQualcommBluetooth(props)) return CodecState.UNSUPPORTED
                return state(entry, report.a2dpEvidence, SnapdragonGuard.qhsNvmActive(props))
            }
            CodecDomain.LE_AUDIO -> report.leAudioState.split(';')
            CodecDomain.HFP -> report.hfpState.split(';')
        }
        if (fields.first() == "unmatched") return CodecState.DISABLED
        if (entry.category == Category.UNSUPPORTED) return CodecState.UNSUPPORTED
        // 選択候補や現在の出力に現れただけの Opus は、オフロード登録の根拠にしない。
        val enabled = when (entry.name) {
            LE_LC3 -> fields.first() == "installed" || "policy=unlocked" in fields
            LE_OPUS -> fields.any { it.startsWith("offload=") && "Opus" in it }
            AURACAST -> "auracast=true" in fields
            LE_APTX -> "codecExt=true" in fields && report.status["osi_prop_bool_ready"] == "1"
            HFP_LC3 -> "lc3Swb=true" in fields
            APTX_VOICE -> "aptxVoice=true" in fields &&
                (report.status["aptx_voice_prop_ready"] == "1" || report.status["osi_prop_bool_ready"] == "1")
            else -> false
        }
        return when {
            !enabled -> CodecState.DISABLED
            entry.category == Category.UNLOCKABLE -> CodecState.UNLOCKED_ADSP
            else -> CodecState.ACTIVE_ADSP
        }
    }

    fun state(entry: CodecEntry, evidence: CodecEvidence, qhsActive: Boolean = false): CodecState {
        if (entry.category == Category.UNSUPPORTED) return CodecState.UNSUPPORTED
        // Lossless は独立した優先度を持たず、Adaptive の送信・ADSP 実績を共有する。
        val index = entry.index ?: when {
            entry.name != APTX_LOSSLESS -> return CodecState.UNSUPPORTED
            !qhsActive -> return CodecState.DISABLED
            else -> 5
        }
        val active = when (index) {
            7 -> listOf(7, 11)
            8 -> listOf(8, 9)
            else -> listOf(index)
        }
        val matches = active.filter { it in evidence.supported && (evidence.priorities[it] ?: -1) > 0 }
        if (matches.isEmpty()) return CodecState.DISABLED
        val adsp = index != 10 && matches.any { it != 11 && it in evidence.offloaded }
        if (index == 5 && !adsp) return CodecState.DISABLED
        return when (entry.category) {
            Category.UNLOCKABLE -> if (adsp) CodecState.UNLOCKED_ADSP else CodecState.UNLOCKED_SW
            Category.STOCK_ENHANCEABLE -> if (adsp) CodecState.ACTIVE_ADSP else CodecState.ACTIVE_SW
            Category.UNSUPPORTED -> CodecState.UNSUPPORTED
        }
    }
}
