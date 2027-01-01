package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDateTime

class CodecStatusChangesTest {
    @Test fun measuredGateRepairsOnlySupportedCodecIndexes() {
        val initial = "0=SBC,7=LHDC V5,8=SSC,9=SSC UHQ,10=aptX LL"
        val summaries = CodecSummaries(initial, "7=8001,11=5002", "7=8001")
        repeat(2) { summaries.reconcileSupportedIndexes(hasLhdcv5 = false) }
        assertEquals("0=SBC,11=LHDC V5,7=SSC,8=SSC UHQ,10=aptX LL", summaries.supported)
        assertEquals("7=8001,11=5002", summaries.priorities)
        assertEquals("7=8001", summaries.offloading)
        summaries.reconcileSupportedIndexes(hasLhdcv5 = true)
        assertEquals(initial, summaries.supported)
    }

    private val adaptive = CodecDiagnostic(5, "AptX-Adaptive", 0xad00d7ffL, 2, 2, 2, 4201)
    private val aptx = CodecDiagnostic(2, "aptX", 16797695L, 2, 1, 2, 3001)

    @Test fun logsOnlyChangesIncludingFallbackAndRawIds() {
        val changes = CodecStatusChanges()
        val choices = listOf(adaptive.copy(sampleRate = 11), aptx)
        fun update(current: CodecDiagnostic? = adaptive, raw: Int = 8, normalized: Int = 2048) =
            changes.changed(current, choices, raw, normalized)

        assertEquals("raw=8 normalized=2048 current=[index=5 name=AptX-Adaptive sampleRate=2 " +
            "bitsPerSample=2 channelMode=2 priority=4201] selectable=[5:AptX-Adaptive:11:2,2:aptX:2:2]", update())
        assertNull(update())
        assertNotNull(update(raw = 0))
        assertNotNull(update(raw = 0, normalized = 0))
        assertNotNull(update(aptx, 0, 0))
        assertNull(update(aptx, 0, 0))
        assertNotNull(changes.changed(aptx, listOf(aptx), 0, 0))
        assertNotNull(update(null))
        assertNull(update(null))
        assertNotNull(update())
        assertNotNull(update(adaptive.copy(priority = 0)))
    }

    @Test fun preferenceContainsOnlyCodecFields() {
        val requested = adaptive.copy(name = "00:11:22:33:44:55").preference()
        assertEquals("index=5 extendedCodecId=2902513663 sampleRate=2 bitsPerSample=2 channelMode=2 priority=4201", requested)
        assertFalse(requested.contains("00:11"))
        assertTrue("extendedCodecId=-" in aptx.copy(extendedCodecId = null).preference())
    }

    @Test fun nativeStatusFitsLogLinesAndPreservesRawFields() {
        val raw = "aptx_ad_tx_raw=" + "ab".repeat(43)
        val status = "aptx_ad_prs_hits=1;".repeat(45) + raw + ";aptx_ad_peer_raw=" + "cd".repeat(43)
        val parts = nativeStatusParts(status)
        assertEquals(status, parts.joinToString(""))
        assertTrue(parts.size > 1 && parts.all { it.length <= 900 })
        assertTrue(parts.any { raw in it })
        assertTrue(nativeStatusParts("").isEmpty())
        assertEquals(listOf(900, 900, 1), nativeStatusParts("x".repeat(1801)).map { it.length })
    }

    @Test fun sepAdjustDiagnosticsPreserveCodecReadinessAndNativeState() {
        val prefix = "state=installed;gates=0x9;sink_sbc_idx=12;aptx_ll_ready=1;sep_patch=1;sep_limit=8;sep_cap=19;"
        val adjust = "sep_adj_patch=1;rva_sep_adj_patch=0x5a2d6c;sep_adj_limit=8;"
        val suffix = "lhdcv5_sw_ready=1;rva_offload_rsp=0x0"
        val status = prefix + adjust + suffix
        assertEquals(nativeStateSignature(prefix + suffix), nativeStateSignature(status))
        assertTrue(CodecPolicy.lhdcv5SoftwareReady(status))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady(status.replace("lhdcv5_sw_ready=1", "lhdcv5_sw_ready=0")))
        assertEquals(listOf(prefix + adjust + "lhdcv5_sw_ready=1"), nativeInitLines(status))
    }

    @Test fun nativeInitKeepsShortLinesAndNumbersLongLinesWithoutLosingFields() {
        for (status in listOf("", "state=installed", "x".repeat(900))) {
            assertEquals(listOf(status), nativeInitLines(status))
        }
        val status = "state=installed;" + (1..160).joinToString(";") { "codec_${it}_hits=$it" }
        val lines = nativeInitLines(status)
        assertTrue(lines.size >= 3)
        val restored = lines.mapIndexed { index, line ->
            val prefix = "part=${index + 1}/${lines.size} "
            assertTrue(line.startsWith(prefix))
            if (index < lines.lastIndex) assertTrue(line.endsWith(';'))
            val logged = DiagnosticText.format(LocalDateTime.now(), "W", "BT", "native_init", line)
            assertTrue(logged.length < 1024 && logged.endsWith(line))
            line.removePrefix(prefix)
        }
        assertEquals(status, restored.joinToString(""))
    }

    @Test fun summariesFillMissingTypesOnlyAndPublishChangesOnce() {
        val summaries = CodecSummaries("", "", "")
        assertTrue(summaries.recordPriorities("0=100") { "0=SBC" })
        assertEquals("0=SBC", summaries.supported)
        assertFalse(summaries.recordPriorities("0=100") { error("補完済み") })
        summaries.recordSupported("0=SBC,1=AAC")
        assertTrue(summaries.recordPriorities("0=200") { error("実測値を保持する") })
        assertFalse(summaries.recordPriorities("") { error("空配列は無視する") })
        assertEquals("0=200", summaries.priorities)
        assertEquals("0=SBC,1=AAC", summaries.supported)
        assertTrue(summaries.recordOffloading("1=150"))
        assertFalse(summaries.recordOffloading("1=150"))
        assertFalse(summaries.recordOffloading(""))
        assertEquals("1=150", summaries.offloading)
        val restored = CodecSummaries("", "0=100", "")
        assertTrue(restored.recordPriorities("0=100") { "0=SBC" })
        assertEquals("0=SBC", restored.supported)
    }

    @Test fun nativeInitClearsStaleOffloadButKeepsMeasuredTypes() {
        val summaries = CodecSummaries("0=SBC,1=AAC", "0=100", "1=150")
        summaries.recordInit("0=200", "") { error("実測値を保持する") }
        assertEquals("0=200", summaries.priorities)
        assertEquals("", summaries.offloading)
        assertFalse(summaries.recordOffloading("0=1001"))
        assertEquals("0=SBC,1=AAC", summaries.supported)
    }

    @Test fun recalculatingOffloadPrioritiesDoesNotReplaceTheLastNativeInit() {
        val summaries = CodecSummaries("", "", "")
        summaries.recordInit("0=1001", "0=1001,2=3001") { "0=SBC" }
        assertFalse(summaries.recordOffloading("0=-1,2=3001"))
        assertEquals("0=1001,2=3001", summaries.offloading)
        val restored = CodecSummaries(summaries.supported, summaries.priorities, summaries.offloading)
        assertFalse(restored.recordOffloading("0=-1,2=3001"))
        restored.recordInit("0=1001", "0=-1,2=3001") { error("実測値を保持する") }
        assertFalse(restored.recordOffloading("0=1001,2=3001"))
        assertEquals("0=-1,2=3001", restored.offloading)
    }

    private class Service {
        @Suppress("UNUSED_PARAMETER")
        fun setCodecConfigPreference(device: BluetoothDevice, config: BluetoothCodecConfig) = true
        @Suppress("UNUSED_PARAMETER")
        fun setCodecConfigPreference(config: BluetoothCodecConfig) = false
    }

    @Test fun preferenceMatchesOnlyExactSignature() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> =
                if (name == "com.android.bluetooth.a2dp.A2dpService") Service::class.java else super.loadClass(name)
        }
        val method = A2dpSymbols(loader).codecPreference()
        assertEquals(Service::class.java.getDeclaredMethod("setCodecConfigPreference",
            BluetoothDevice::class.java, BluetoothCodecConfig::class.java), method)
    }

    @Test fun preferenceIsOptionalAndDoesNotReplaceRequiredHooks() {
        val required = setOf("codec.A2dpNativeInterface.init", "codec.A2dpCodecConfig.assignCodecConfigPriorities",
            "codec.A2dpCodecConfig.assignOffloadCodecConfigPriorities")
        val preference = "codec.A2dpService.setCodecConfigPreference"
        assertTrue(hooksReady(required))
        assertTrue(hooksReady(required + preference))
        assertFalse(hooksReady(required - "codec.A2dpNativeInterface.init" + preference))
        assertNull(A2dpSymbols(javaClass.classLoader!!).codecPreference())
    }

    @Test fun counterIncreasesTriggerReportsAndOnlyRecentEventsAreLogged() {
        val changes = CodecStatusChanges()
        fun update(status: String) = changes.changed(aptx, listOf(aptx), 8, 8, status)
        assertNotNull(update("avdt_rej_hits=0"))
        assertNull(update("avdt_rej_hits=0;sink_aac_decoded_frames=123"))
        assertNotNull(update("avdt_rej_hits=1"))
        assertNull(update("avdt_rej_hits=1"))
        assertNull(update("avdt_rej_hits=0"))
        for (key in listOf("aptx_ad_setcfg_fail", "aptx_ad_bld_fail", "aptx_ad_hal_cfg_fail")) {
            assertNotNull(update("$key=2"))
            assertNull(update("$key=2"))
        }
        assertEquals("state=installed;hits=1;raw=ab", changes.nativeChanges("state=installed;hits=1;raw=ab"))
        assertEquals("state=installed;hits=2", changes.nativeChanges("state=installed;hits=2;raw=ab"))
        val events = (1..8).map { "$it 10ms AVDT_PRS" }
        val ring = events.joinToString("\n")
        assertEquals(events.takeLast(4), changes.recentEvents(ring))
        assertTrue(changes.recentEvents(ring).isEmpty())
        assertEquals(listOf("9 10ms AVDT_REJ"), changes.recentEvents("$ring\n9 10ms AVDT_REJ"))
        assertTrue(aptx.preference(0, 2, 0, -1).endsWith(" cs2=2 cs4=-1"))
    }

    @Test fun reportChangedPeerCapabilityEvenWhenCodecIsUnchanged() {
        val changes = CodecStatusChanges()
        fun update(cap: Int) = changes.changed(adaptive, listOf(adaptive), 0, 2048,
            "state=installed;aptx_ad_r22_peer_cap=$cap;")
        assertNotNull(update(1))
        assertNull(update(1))
        assertNotNull(update(0))
        assertNull(update(0))
    }

    @Test fun missingNativeLibraryReturnsAnEmptyRing() {
        // ホスト側には JNI の実装がないため、旧ライブラリと同じ呼び出し失敗を確認できる。
        val bridge = NativeBridge(javaClass.classLoader!!)
        assertEquals("", bridge.events())
    }

    @Test fun sanitizedExceptionIncludesOriginAndFitsLimit() {
        val error = IllegalStateException("AA:BB:CC:DD:EE:FF\n" + "x".repeat(300))
        error.stackTrace = arrayOf(StackTraceElement("Hook", "call", "Hook.kt", 31))
        val summary = error.diagnosticSummary()
        assertTrue(summary.startsWith("IllegalStateException: <MAC> "))
        assertTrue(summary.length <= 200 && summary.endsWith(" @ Hook.kt:31"))
    }
}
