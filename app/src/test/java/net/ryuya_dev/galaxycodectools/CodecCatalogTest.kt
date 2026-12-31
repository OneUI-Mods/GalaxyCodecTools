package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecCatalogTest {
    private val entries = CodecCatalog.entries
    private val a2dp = entries.filter { it.domain == CodecDomain.A2DP }
    private val extensions = entries.filter { it.domain != CodecDomain.A2DP }

    @Test fun completeCatalog() {
        assertEquals(18, entries.size)
        assertEquals(11, a2dp.size)
        fun names(category: Category) = a2dp.filter { it.category == category }.map { it.name }.toSet()
        assertEquals(setOf("aptX Low Latency", "aptX HD", "LHDC v5", "Opus", "aptX Adaptive", "aptX Lossless"), names(Category.UNLOCKABLE))
        assertEquals(setOf("SBC", "AAC", "aptX", "LDAC", "SSC / SSC UHQ"), names(Category.STOCK_ENHANCEABLE))
        assertEquals(emptySet<String>(), names(Category.UNSUPPORTED))
        assertEquals(Category.entries.toSet(), CodecCatalog.categories)
        val sbc = a2dp.single { it.index == 0 }
        assertEquals("328 / up to 648 (XQ)", sbc.bitrate)
        assertTrue(sbc.specs { "最大 $it" }.startsWith("328 / 最大 648 (XQ) kbps"))
        val lossless = entries.single { it.name == "aptX Lossless" }
        assertEquals(null, lossless.index)
        val ldac = entries.single { it.index == 4 }
        assertEquals("44.1 / 48 / 88.2 / 96", ldac.sampleRate)
        assertEquals("16 / 24 / 32", ldac.depth)
        val adaptive = entries.single { it.index == 5 }
        assertEquals("aptX Adaptive", adaptive.name)
        assertEquals("44.1 / 48 / 96", adaptive.sampleRate)
        assertEquals("24", adaptive.depth)
        assertEquals("up to 1200", lossless.bitrate)
        assertEquals("最大 1200 kbps  ·  44.1 kHz  ·  24 bit\nADSP + QHS (opt-in)", lossless.specs { "最大 $it" })
    }

    @Test fun aptxLlRequiresItsOwnNameAndPositivePriority() {
        val entry = entries.single { it.index == 10 }
        assertEquals("SW (Experimental)", entry.path)
        val report = Snapshot(pid = 1, supportedCodecTypes = "10=AptX-LL", prioritiesSummary = "10=3501",
            nativeStatus = "gates=0x9", offloadingSummary = "10=3501")
        assertEquals(CodecState.UNLOCKED_SW, CodecCatalog.state(entry, CodecEvidence.from(report)))
        assertEquals(listOf("aptX Low Latency"), CodecCatalog.sourceCodecs(report))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(supportedCodecTypes = "10=SSC")))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(prioritiesSummary = "10=-1")))
    }

    @Test fun extensionsHaveIndependentDomainsAndNoCustomPriority() {
        assertTrue(extensions.all { it.index == null })
        assertEquals(listOf("LC3 (LE Audio)", "Opus / Opus Hi-Res (LE Audio)", "Auracast (Broadcast)",
            "aptX Adaptive LE / aptX Lite", "LC3Q"),
            extensions.filter { it.domain == CodecDomain.LE_AUDIO }.map { it.name })
        assertEquals(listOf("HFP LC3-SWB", "aptX Voice"),
            extensions.filter { it.domain == CodecDomain.HFP }.map { it.name })
        assertEquals(listOf(Category.STOCK_ENHANCEABLE, Category.UNLOCKABLE, Category.STOCK_ENHANCEABLE,
            Category.UNLOCKABLE, Category.UNSUPPORTED, Category.UNLOCKABLE, Category.UNLOCKABLE),
            extensions.map { it.category })
        assertEquals(listOf("64–124 / ch", "up to 256", "up to 96 / ch", "ABR", "—", "64", "64"),
            extensions.map { it.bitrate })
        assertTrue(extensions[2].specs { "最大 $it" }.startsWith("最大 96 kbps / ch"))
        assertFalse("kbps" in extensions[3].specs { it })
        assertFalse("kbps" in extensions[4].specs { it })
    }

    @Test fun eachProfileCanReportBeforeA2dpAndNeverEntersTheSourceList() {
        val report = Snapshot(pid = 1,
            leAudioState = "installed;offload=LC3,Opus Hi-Res;auracast=true;codecExt=true;btMicOff=true",
            hfpState = "installed;lc3Swb=true;aptxVoice=true;btMicOff=true",
            nativeStatus = "osi_prop_bool_ready=1;aptx_voice_prop_ready=1")
        assertTrue(CodecCatalog.waiting(CodecDomain.A2DP, report))
        assertFalse(CodecCatalog.waiting(CodecDomain.LE_AUDIO, report))
        assertFalse(CodecCatalog.waiting(CodecDomain.HFP, report))
        assertTrue(CodecCatalog.waiting(CodecDomain.HFP, report.copy(hfpState = "")))
        assertTrue(CodecCatalog.waiting(CodecDomain.LE_AUDIO, report.copy(leAudioState = "")))
        assertEquals(listOf(CodecState.ACTIVE_ADSP, CodecState.UNLOCKED_ADSP, CodecState.ACTIVE_ADSP,
            CodecState.UNLOCKED_ADSP, CodecState.UNSUPPORTED, CodecState.UNLOCKED_ADSP, CodecState.UNLOCKED_ADSP),
            extensions.map { CodecCatalog.state(it, report) })
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report))
        val mixed = report.copy(supportedCodecTypes = "0=SBC", prioritiesSummary = "0=1001")
        assertEquals(listOf("SBC"), CodecCatalog.sourceCodecs(mixed))
        assertEquals(CodecState.ACTIVE_SW, CodecCatalog.state(a2dp.first(), mixed))
        for (entry in extensions) {
            val expected = if (entry.name == "LC3Q") CodecState.UNSUPPORTED else CodecState.DISABLED
            assertEquals(expected, CodecCatalog.state(entry, Snapshot(pid = 1)))
            assertEquals(expected, CodecCatalog.state(entry, report.copy(
                leAudioState = "partial;policy=stock;sel=Opus;offload=LC3;auracast=false;codecExt=false",
                hfpState = "partial;lc3Swb=false;aptxVoice=false;activeSwb=aptx_voice")))
        }
    }

    @Test fun unmatchedProfilesDisableAllEntriesEvenWithPositiveFlagsAndNativeHooks() {
        val report = Snapshot(pid = 1,
            leAudioState = "unmatched;policy=unlocked;offload=LC3,Opus;auracast=true;codecExt=true",
            hfpState = "unmatched;lc3Swb=true;aptxVoice=true",
            nativeStatus = "osi_prop_bool_ready=1;aptx_voice_prop_ready=1",
            supportedCodecTypes = "0=SBC", prioritiesSummary = "0=1001")
        for (entry in extensions) assertEquals(entry.name, CodecState.DISABLED, CodecCatalog.state(entry, report))
        assertEquals(CodecState.ACTIVE_SW, CodecCatalog.state(a2dp.first(), report))
    }

    @Test fun vendorFlagsNeedCompatibleNativeHooksAndOpusNeedsOffloadEvidence() {
        val report = Snapshot(pid = 1, leAudioState = "partial;policy=unlocked;codecExt=true;offload=Opus",
            hfpState = "partial;aptxVoice=true")
        fun state(name: String, status: String = "") =
            CodecCatalog.state(extensions.single { it.name == name }, report.copy(nativeStatus = status))
        assertEquals(CodecState.ACTIVE_ADSP, state("LC3 (LE Audio)"))
        assertEquals(CodecState.UNLOCKED_ADSP, state("Opus / Opus Hi-Res (LE Audio)"))
        val vendor = "aptX Adaptive LE / aptX Lite"
        assertEquals(CodecState.DISABLED, state(vendor))
        assertEquals(CodecState.DISABLED, state("aptX Voice"))
        assertEquals(CodecState.DISABLED, state(vendor, "osi_prop_bool_ready=0;aptx_voice_prop_ready=1"))
        assertEquals(CodecState.DISABLED, state("aptX Voice", "osi_prop_bool_ready=0;aptx_voice_prop_ready=0"))
        assertEquals(CodecState.UNLOCKED_ADSP, state("aptX Voice", "osi_prop_bool_ready=1;aptx_voice_prop_ready=0"))
        assertEquals(CodecState.UNLOCKED_ADSP, state("aptX Voice", "osi_prop_bool_ready=1"))
        assertEquals(CodecState.UNLOCKED_ADSP, state(vendor, "osi_prop_bool_ready=1"))
        assertEquals(CodecState.UNLOCKED_ADSP, state("aptX Voice", "aptx_voice_prop_ready=1"))
    }

    @Test fun requireSupportAndPositivePriority() {
        val hd = entries.single { it.index == 3 }
        val evidence = CodecEvidence(setOf(3), mapOf(3 to 4001), setOf(3))
        assertEquals(CodecState.UNLOCKED_ADSP, CodecCatalog.state(hd, evidence))
        assertEquals(CodecState.UNLOCKED_SW, CodecCatalog.state(hd, evidence.copy(offloaded = emptySet())))
        assertEquals(CodecState.DISABLED, CodecCatalog.state(hd, evidence.copy(supported = emptySet())))
        for (value in listOf(-1, 0)) {
            assertEquals(CodecState.DISABLED, CodecCatalog.state(hd, evidence.copy(priorities = mapOf(3 to value))))
        }
    }

    @Test fun legacyLhdcAndSscCanShareAnEarlyReportedIndex() {
        val report = Snapshot(pid = 1, nativeStatus = "state=installed;gates=0x9",
            prioritiesSummary = "7=8001,8=9001,11=5002", offloadingSummary = "7=8001")
        for (name in listOf("LHDC V5", "LHDCv5", "lhdc-V5")) {
            val evidence = CodecEvidence.from(report.copy(supportedCodecTypes = "7=$name,7=SSC,8=SSC UHQ"))
            assertEquals(setOf(8, 9, 11), evidence.supported)
            assertEquals(mapOf(8 to 8001, 9 to 9001, 11 to 5002), evidence.priorities)
            assertEquals(setOf(8), evidence.offloaded)
            assertEquals(setOf(11), CodecEvidence.from(report.copy(supportedCodecTypes = "7=$name")).supported)
        }
        assertEquals(setOf(7, 8), CodecEvidence.from(report.copy(
            nativeStatus = "gates=0xf", supportedCodecTypes = "7=LHDC V5,8=SSC")).supported)
    }

    @Test fun legacySscIsNotLhdcv5() {
        val report = Snapshot(pid = 1, nativeStatus = "inline_gates=1;gates=0x9",
            supportedCodecTypes = "7=SSC", prioritiesSummary = "7=8001", offloadingSummary = "7=8001")
        assertEquals(listOf("SSC / SSC UHQ"), CodecCatalog.sourceCodecs(report))
        assertEquals(listOf("SSC / SSC UHQ"), CodecCatalog.sourceCodecs(report.copy(nativeStatus = "")))
        assertEquals(CodecState.ACTIVE_ADSP, CodecCatalog.state(entries.single { it.index == 8 },
            CodecEvidence.from(report)))
    }

    @Test fun reportedSnapshot() {
        val evidence = CodecEvidence.from(Snapshot(
            supportedCodecTypes = "0=SBC,1=AAC,2=aptX,3=aptX HD,4=LDAC,6=Opus,7=LHDCV5,8=SSC",
            prioritiesSummary = "0=1001,1=2001,2=3001,3=4001,4=5001,6=-1,7=5002,8=8001,9=0",
            offloadingSummary = "0=1001,2=3001,8=8001,3=4001,4=-1,-,-,-,-",
            pid = 1, updatedAt = 1L,
        ))
        assertEquals(listOf(CodecState.ACTIVE_ADSP, CodecState.ACTIVE_SW, CodecState.ACTIVE_ADSP,
            CodecState.DISABLED, CodecState.UNLOCKED_ADSP, CodecState.ACTIVE_SW, CodecState.UNLOCKED_SW, CodecState.DISABLED,
            CodecState.ACTIVE_ADSP, CodecState.DISABLED, CodecState.DISABLED),
            a2dp.map { CodecCatalog.state(it, evidence) })
        assertEquals(CodecState.ACTIVE_ADSP, CodecCatalog.state(entries.single { it.index == 4 },
            evidence.copy(offloaded = setOf(4))))
    }

    @Test fun defaultReceiverShowsAacWithoutCountingEarlierOpusHits() {
        val settings = CodecSettings(a2dpSinkMode = true, unlockOpus = true)
        val report = Snapshot(
            sinkMode = settings.sinkEnabled, sinkAacBaseline = 0, sinkOpusBaseline = 2, pid = 1,
            nativeStatus = "sink_supported=1;sink_decoder=1;sink_aac_hits=1;sink_opus_hits=2",
        )
        assertEquals(SinkCodecs(opus = false, aac = true), settings.sinkCodecs)
        assertEquals(listOf("SBC", "AAC"), CodecCatalog.sinkCodecs(report))
    }

    @Test fun sinkCieAcceptanceIsSeparateFromInitialization() {
        val status = "state=installed;is_supported=1;sink_opus_hits=4;sink_supported=1;sink_codec_hits=0"
        val report = Snapshot(nativeStatus = status, sinkMode = true, sinkOpusBaseline = 3, pid = 1)
        assertEquals("1", report.status["is_supported"])
        assertEquals("1", report.status["sink_supported"])
        assertEquals("0", report.status["sink_codec_hits"])
        assertEquals(4L, sinkOpusHits(status))
        assertEquals(listOf("SBC", "Opus"), CodecCatalog.sinkCodecs(report))
        val previous = report.copy(nativeStatus = status.replace("sink_codec_hits=0", "sink_codec_hits=12"),
            sinkOpusBaseline = 4)
        assertEquals("12", previous.status["sink_codec_hits"])
        assertEquals(listOf("SBC"), CodecCatalog.sinkCodecs(previous))
        val missing = report.copy(nativeStatus = status.replace("sink_supported=1", "sink_supported=0"))
        assertEquals(listOf("SBC"), CodecCatalog.sinkCodecs(missing))
    }

    @Test fun aacRequiresBothHooksAndNewInitializationHits() {
        val status = "sink_supported=1;sink_decoder=1;sink_aac_hits=3;sink_aac_decoder_hits=0;sink_opus_hits=2"
        val report = Snapshot(nativeStatus = status, sinkMode = true, sinkAacBaseline = 2,
            sinkOpusBaseline = 1, pid = 1)
        assertEquals(listOf("SBC", "AAC", "Opus"), CodecCatalog.sinkCodecs(report))
        assertEquals(listOf("SBC", "AAC"), CodecCatalog.sinkCodecs(report.copy(sinkOpusBaseline = 2)))
        for (key in listOf("sink_decoder", "sink_supported")) {
            for (value in listOf("", "$key=0")) {
                val partial = report.copy(nativeStatus = status.replace("$key=1", value))
                assertEquals(false, "AAC" in CodecCatalog.sinkCodecs(partial))
            }
        }
        val requested = status.replace("sink_aac_decoder_hits=0", "sink_aac_decoder_hits=9")
        for (baseline in listOf(-1L, 3L, 4L)) {
            val old = report.copy(nativeStatus = requested, sinkAacBaseline = baseline)
            assertEquals(listOf("SBC", "Opus"), CodecCatalog.sinkCodecs(old))
        }
        assertEquals(emptyList<String>(), CodecCatalog.sinkCodecs(report.copy(sinkMode = false)))
    }

    @Test fun sourceAndSinkHaveIndependentEvidence() {
        val report = Snapshot(
            supportedCodecTypes = "0=SBC,1=AAC,2=aptX,3=aptX HD,4=LDAC,6=Opus,7=LHDCV5,8=SSC",
            prioritiesSummary = "0=1001,1=2001,2=3001,3=4001,4=5001,6=4501,7=5002,8=8001,9=0",
            offloadingSummary = "0=1001,2=3001,8=8001,3=4001,4=5001,-,-,-,-",
            nativeStatus = "state=installed;opus_hits=11;sink_opus_hits=4",
            sinkMode = true, sinkOpusBaseline = 3, pid = 1,
        )
        val source = listOf("SBC", "AAC", "aptX", "aptX HD", "LDAC", "LHDC v5", "Opus", "SSC / SSC UHQ")
        assertEquals(source, CodecCatalog.sourceCodecs(report))
        assertEquals(listOf("SBC", "Opus"), CodecCatalog.sinkCodecs(report))
        val stopped = report.copy(sinkMode = false)
        assertEquals(source, CodecCatalog.sourceCodecs(stopped))
        assertEquals(emptyList<String>(), CodecCatalog.sinkCodecs(stopped))
        assertEquals(emptyList<String>(), CodecCatalog.sinkCodecs(report.copy(sinkMode = null)))
        assertEquals(CodecEvidence.from(report), CodecEvidence.from(stopped))
        assertEquals(listOf("SBC"), CodecCatalog.sinkCodecs(report.copy(sinkOpusBaseline = 4)))
        assertEquals(listOf("SBC"), CodecCatalog.sinkCodecs(report.copy(sinkOpusBaseline = -1)))
        assertEquals(listOf("SBC"), CodecCatalog.sinkCodecs(report.copy(nativeStatus = "opus_hits=99")))
    }

    @Test fun adaptiveRequiresAdspEvidenceAndDistinctName() {
        val report = Snapshot(pid = 42, properties = "${SnapdragonGuard.QCOM_BT_SOC}=wcn", supportedCodecTypes = "5=AptX-Adaptive",
            prioritiesSummary = "5=4201", offloadingSummary = "5=4201")
        assertEquals(listOf("aptX Adaptive"), CodecCatalog.sourceCodecs(report))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(supportedCodecTypes = "5=LC3")))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(offloadingSummary = "")))
    }

    @Test fun staleAdaptiveEvidenceDoesNotHideCommonCodecsOrOverrideRadioDetection() {
        val report = Snapshot(pid = 1, snapdragonSupported = true, supportedCodecTypes = "0=SBC,4=LDAC,5=AptX-Adaptive",
            prioritiesSummary = "0=1001,4=5001,5=6001", offloadingSummary = "4=5001,5=6001",
            properties = "${SnapdragonGuard.QHS_NVM}=1")
        val current = mapOf(SnapdragonGuard.COMPANION to "1", SnapdragonGuard.APTX_R22 to "true")
        assertEquals(listOf("SBC", "LDAC"), CodecCatalog.sourceCodecs(report, current))
        for (name in listOf("aptX Adaptive", "aptX Lossless")) {
            assertEquals(CodecState.UNSUPPORTED, CodecCatalog.state(entries.single { it.name == name }, report, current))
        }
    }

    @Test fun losslessRequiresQhsAndAdaptiveOffload() {
        val entry = entries.single { it.name == "aptX Lossless" }
        val radio = mapOf(SnapdragonGuard.QCOM_BT_SOC to "wcn")
        val adaptive = Snapshot(pid = 1, properties = radio.summary(), supportedCodecTypes = "5=AptX-Adaptive",
            prioritiesSummary = "5=4201", offloadingSummary = "5=4201")
        val enabled = adaptive.copy(properties = "${adaptive.properties}\n${SnapdragonGuard.APTX_R22}=true")
        for (report in listOf(
            adaptive, enabled,
            adaptive.copy(nativeStatus = "aptx_ad_rate=44100"),
            adaptive.copy(nativeStatus = "aptx_ad_rate=48000;aptx_ad_lossless_hits=2"),
            enabled.copy(nativeStatus = "aptx_ad_rate=44100;aptx_ad_lossless_hits=2"),
        )) {
            assertEquals(CodecState.DISABLED, CodecCatalog.state(entry, CodecEvidence.from(report)))
            assertEquals(listOf("aptX Adaptive"), CodecCatalog.sourceCodecs(report))
        }
        val verified = adaptive.copy(properties = "${SnapdragonGuard.QHS_NVM}=1")
        assertEquals(CodecState.UNLOCKED_ADSP, CodecCatalog.state(entry, verified))
        assertEquals(CodecState.DISABLED, CodecCatalog.state(entry, verified, radio))
        assertEquals(CodecState.UNLOCKED_ADSP, CodecCatalog.state(entry, CodecEvidence.from(verified), true))
        assertEquals(listOf("aptX Adaptive", "aptX Lossless"), CodecCatalog.sourceCodecs(verified))
        assertEquals(listOf("aptX Adaptive"), CodecCatalog.sourceCodecs(verified, radio))
        for (report in listOf(verified.copy(prioritiesSummary = "5=0"), verified.copy(offloadingSummary = ""),
            verified.copy(supportedCodecTypes = "5=LC3"))) {
            assertEquals(CodecState.DISABLED, CodecCatalog.state(entry, CodecEvidence.from(report), true))
            assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report))
        }
    }
}
