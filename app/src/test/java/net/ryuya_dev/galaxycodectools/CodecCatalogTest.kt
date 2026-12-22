package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Test

class CodecCatalogTest {
    private val entries = CodecCatalog.entries

    @Test fun completeCatalog() {
        assertEquals(11, entries.size)
        fun names(category: Category) = entries.filter { it.category == category }.map { it.name }.toSet()
        assertEquals(setOf("aptX Low Latency", "aptX HD", "LHDC v5", "Opus", "aptX Adaptive", "aptX Lossless"), names(Category.UNLOCKABLE))
        assertEquals(setOf("SBC", "AAC", "aptX", "LDAC", "SSC / SSC UHQ"), names(Category.STOCK_ENHANCEABLE))
        assertEquals(emptySet<String>(), names(Category.UNSUPPORTED))
        assertEquals(setOf(Category.UNLOCKABLE, Category.STOCK_ENHANCEABLE), CodecCatalog.categories)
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
            entries.map { CodecCatalog.state(it, evidence) })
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
        val report = Snapshot(pid = 42, supportedCodecTypes = "5=AptX-Adaptive",
            prioritiesSummary = "5=4201", offloadingSummary = "5=4201")
        assertEquals(listOf("aptX Adaptive"), CodecCatalog.sourceCodecs(report))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(supportedCodecTypes = "5=LC3")))
        assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report.copy(offloadingSummary = "")))
    }

    @Test fun losslessRequiresQhsAndAdaptiveOffload() {
        val entry = entries.single { it.name == "aptX Lossless" }
        val adaptive = Snapshot(pid = 1, supportedCodecTypes = "5=AptX-Adaptive",
            prioritiesSummary = "5=4201", offloadingSummary = "5=4201")
        val enabled = adaptive.copy(properties = "${SnapdragonGuard.APTX_R22}=true")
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
        assertEquals(CodecState.UNLOCKED_ADSP, CodecCatalog.state(entry, CodecEvidence.from(verified), true))
        assertEquals(listOf("aptX Adaptive", "aptX Lossless"), CodecCatalog.sourceCodecs(verified))
        assertEquals(listOf("aptX Adaptive"), CodecCatalog.sourceCodecs(verified, qhsActive = false))
        for (report in listOf(verified.copy(prioritiesSummary = "5=0"), verified.copy(offloadingSummary = ""),
            verified.copy(supportedCodecTypes = "5=LC3"))) {
            assertEquals(CodecState.DISABLED, CodecCatalog.state(entry, CodecEvidence.from(report), true))
            assertEquals(emptyList<String>(), CodecCatalog.sourceCodecs(report))
        }
    }
}
