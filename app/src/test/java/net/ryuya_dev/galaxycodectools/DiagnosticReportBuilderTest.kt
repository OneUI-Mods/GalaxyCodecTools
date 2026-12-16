package net.ryuya_dev.galaxycodectools

import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportBuilderTest {
    private val time = ZonedDateTime.parse("2026-01-02T03:04:05+09:00")

    @Test fun completeReportRedactsEverySection() {
        val mac = "Ab:CD:ef:01:02:03"
        val device = mapOf("Model" to "SM-S928", "One UI" to "6.1", "Fingerprint" to mac,
            "com.android.bluetooth" to "14", "com.android.settings" to "14")
        val settings = CodecSettings(preset = PriorityPreset.CUSTOM, custom = mapOf(4 to 100))
        val snapshot = Snapshot(pid = 42, updatedAt = 100, hookReady = true, snapdragonSupported = true,
            nativeStatus = "state=partial;scan_mask=0x3;rva_sup=0x100;opus_hits=2;peer=$mac",
            hooks = "codec.init", missingHooks = "codec.cleanup", properties = "radio=$mac",
            prioritiesSummary = "0=1001", offloadingSummary = "1=2001", supportedCodecTypes = "0=SBC",
            profileDiag = "leActive=true;peer=$mac;",
            sinkMode = true, settingsState = "crash_guard", nativeEvents = "1 0ms HOOK $mac\n2 3ms AVDT_RSP")
        val logs = List(400) { "event=$it $mac" }
        val text = DiagnosticReportBuilder.build("0.3.0", 12, device, settings, snapshot, logs, time, Locale.JAPAN)
        for (field in listOf("Galaxy Codec Tools 0.3.0 (12)", "2026-01-02T03:04:05+09:00", "locale=ja-JP",
            "Model=SM-S928", "One UI=6.1", "Fingerprint=<MAC>", "com.android.bluetooth=14", "com.android.settings=14",
            "masterEnabled=true", "unlockAptxAdaptive=false", "preset=CUSTOM", "custom={4=100}", "offloadLdac=false", "unlockSinkAac=true",
            "state=partial", "scan_mask=0x3", "rva_sup=0x100", "opus_hits=2", "peer=<MAC>", "radio=<MAC>",
            "hooks=codec.init", "missingHooks=codec.cleanup", "supportedCodecTypes=0=SBC", "prioritiesSummary=0=1001",
            "offloadingSummary=1=2001", "sinkMode=true", "event=0 <MAC>", "event=399 <MAC>")) {
            assertTrue(field, text.contains(field))
        }
        assertFalse(text.contains(mac))
        assertTrue("[Multipoint & LE Audio]\nleActive=true;peer=<MAC>;" in text)
        assertTrue("[Native Event Ring]\n1 0ms HOOK <MAC>\n2 3ms AVDT_RSP" in text)
        val snapshotLines = text.substringAfter("[Snapshot]").substringBefore("[Diagnostic Log]").lines()
        assertTrue("settingsState=crash_guard" in snapshotLines)
        assertEquals(400, text.lineSequence().count { it.startsWith("event=") })
    }

    @Test fun suggestedFileName() {
        assertEquals("galaxy-codec-tools-diag-20260102-030405.txt", DiagnosticReportBuilder.fileName(time))
    }

    @Test fun adaptiveDiagnosticsIncludeCompanionAndNativeCounters() {
        val props = mapOf("debug.galaxycodectools.aptx_ad_hal" to "1")
        assertTrue(SnapdragonGuard.aptxAdaptiveCompanionActive(props))
        assertFalse(SnapdragonGuard.aptxAdaptiveCompanionActive(emptyMap()))
        val status = "aptx_ad_ready=1;aptx_ad_mask=0xfffff;aptx_ad_conflicts=0;aptx_ad_hits=3;" +
            "aptx_ad_hal_hits=2;aptx_ad_offload_hits=1;rva_vendor_init=0x100;rva_codec_equals=0x200;" +
            "aptx_ad_lossless_hits=1;aptx_ad_rate=44100;rva_avdt_prs=0x9baca0;rva_avdt_bld=0x9ba4a8;" +
            "aptx_ad_avdt_rej_hits=1;aptx_ad_last_rej_err=0xc1;aptx_ad_last_rej_param=0x7;" +
            "aptx_ad_peer_losc=42;aptx_ad_peer_raw=2a00ffd7;aptx_ad_tx_raw=2a00ffd7"
        val report = DiagnosticReportBuilder.build("0.3.0", 12, props, CodecSettings(unlockAptxAdaptive = true),
            Snapshot(pid = 1, nativeStatus = status), emptyList())
        assertTrue("[Multipoint & LE Audio]\n(unavailable)" in report)
        assertTrue("[Native Event Ring]\n(empty)" in report)
        assertTrue("15:vendor_init 16:codec_equals 17:factory 18:avdt_prs 19:avdt_bld" in report)
        for (field in status.split(';') + "unlockAptxAdaptive=true" + "debug.galaxycodectools.aptx_ad_hal=1")
            assertTrue(field, field in report.lines())
    }

    @Test fun snapshotTimestampAloneDoesNotRequireSaving() {
        val previous = Snapshot(pid = 1, updatedAt = 10, nativeEvents = "1 0ms HOOK")
        assertFalse(previous.copy(updatedAt = 20).needsWrite(previous))
        assertTrue(previous.needsWrite(previous.copy(updatedAt = 0)))
        assertTrue(previous.copy(nativeEvents = "2 1ms HOOK").needsWrite(previous))
        val changed = previous.copy(profileDiag = "leActive=false;")
        assertTrue(changed.needsWrite(previous))
        assertFalse(changed.copy(updatedAt = 30).needsWrite(changed))
        assertTrue(previous.copy(sinkMode = false).needsWrite(previous))
        assertTrue(previous.copy(pid = 2).needsWrite(previous))
        assertTrue(previous.copy(settingsState = "installed").needsWrite(previous))
    }
}
