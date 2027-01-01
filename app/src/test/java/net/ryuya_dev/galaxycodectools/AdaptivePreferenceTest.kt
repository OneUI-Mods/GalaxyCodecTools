package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class AdaptivePreferenceTest {
    private fun normalize(
        rate: Int = 2, bits: Int = 2, channel: Int = 2, priority: Int = 1_000_000,
        rates: Int = 0, level: Int = 0, matches: Boolean = true,
    ) = normalizeAdaptivePreference(rate, bits, channel, priority, rates, level, matches)

    @Test fun relaxesInheritedParametersAndRaisesPriority() {
        assertEquals(NormalizedAdaptivePreference(0, 0, 0, 1_000_000, true),
            normalize(rate = 1, bits = 1, channel = 1, priority = 4201, rates = 2))
        assertEquals(normalize().copy(bitsPerSample = 0, changed = true), normalize(bits = 1))
        assertEquals(normalize().copy(changed = true), normalize(priority = -1))
        assertEquals(normalize().copy(changed = true), normalize(matches = false))
    }

    @Test fun respectsCapabilitiesAndCompatibilityLevel() {
        assertEquals(0, normalize(rate = 8, rates = 3).sampleRate)
        assertEquals(0, normalize(rate = 1, level = 1).sampleRate)
        assertEquals(0, normalize(rate = 8, level = 2).sampleRate)
        assertFalse(normalize(rate = 8, rates = 10, level = 1).changed)
        assertFalse(normalize(rate = 1).changed)
        assertFalse(normalize(rate = 0, bits = 0, channel = 0, priority = 1_000_001).changed)
    }

    @Test fun rejectsCompositeAndNegativeValuesEvenWithoutCapabilities() {
        for (invalid in listOf(3, 0xA, 0xB, -1, Int.MIN_VALUE)) {
            for (mask in listOf(0, 0xB, -1)) {
                assertEquals(normalize().copy(sampleRate = 0, changed = true), normalize(rate = invalid, rates = mask))
                assertEquals(NormalizedAdaptivePreference(0, 0, 0, 1_000_000, true),
                    normalizeSelectablePreference(invalid, invalid, invalid, 1_000_000, mask, mask, mask))
            }
        }
        assertEquals(normalize().copy(bitsPerSample = 0, channelMode = 0, changed = true),
            normalize(bits = 3, channel = 3))
    }

    @Test fun normalizesOnlyUnsupportedFieldsAndLowPriority() {
        val highest = 1_000_000
        assertEquals(NormalizedAdaptivePreference(1, 0, 2, highest, true),
            normalizeSelectablePreference(1, 1, 2, 0, 3, 2, 2))
        assertEquals(NormalizedAdaptivePreference(0, 0, 0, highest, true),
            normalizeSelectablePreference(8, 4, 1, -1, 2, 3, 2))
        assertEquals(NormalizedAdaptivePreference(8, 4, 2, highest + 1, false),
            normalizeSelectablePreference(8, 4, 2, highest + 1, 10, 6, 3))
        assertFalse(normalizeSelectablePreference(0, 0, 0, highest, 2, 2, 2).changed)
        assertFalse(normalizeSelectablePreference(1, 1, 1, highest, 0, 0, 0).changed)
        assertTrue(normalizeSelectablePreference(2, 2, 2, 0, 2, 2, 2).changed)
    }

    @Test fun distinguishesParameterChangesAndUnspecifiedAdaptiveMode() {
        assertFalse(shouldOverrideCurrentPeerCodec(true, true))
        assertTrue(shouldOverrideCurrentPeerCodec(false, true))
        assertTrue(shouldOverrideCurrentPeerCodec(true, false))
        assertTrue(shouldOverrideCurrentPeerCodec(false, false))
        assertTrue(sameAdaptiveCodecSpecific(0, 0))
        assertTrue(sameAdaptiveCodecSpecific(0x1000, 0))
        assertTrue(sameAdaptiveCodecSpecific(0x1000, 0x1000))
        assertFalse(sameAdaptiveCodecSpecific(0, 0x1000))
        assertFalse(sameAdaptiveCodecSpecific(0x1000, 0x2000))
    }

    @Test fun reportsFirstBlockOnly() {
        fun reason(device: Boolean, dual: Boolean, ldac: Boolean, uhq: Boolean) =
            detectPreferenceBlockReason(device, dual, false, false, false, ldac, uhq, true)
        assertEquals("no_device", reason(false, true, true, true))
        assertEquals("dual_play", reason(true, true, true, true))
        assertEquals("ldac_disabled", reason(true, false, true, true))
        assertEquals("uhq_disabled", reason(true, false, false, true))
        assertEquals("invalid_legacy_codec_type", reason(true, false, false, false))
        assertEquals("no_device", detectPreferenceBlockReason(false, true, false, false, false))
        assertEquals("dual_play", detectPreferenceBlockReason(true, true, false, false, false))
        assertEquals("no_codec_status", detectPreferenceBlockReason(true, false, false, false, false))
        assertEquals("no_mandatory_codec", detectPreferenceBlockReason(true, false, true, false, false))
        assertEquals("not_selectable", detectPreferenceBlockReason(true, false, true, true, false))
        assertNull(detectPreferenceBlockReason(true, false, true, true, true))
    }

    @Test fun nativeSignatureTracksReadinessAndFailureButIgnoresTraffic() {
        fun signature(ready: Int, step: String, hits: Int = 0) = nativeStateSignature(
            "state=installed;aptx_ad_ready=$ready;aptx_ad_hits=$hits;ad_fail_step=$step;")
        assertNotEquals(signature(0, "none"), signature(1, "none"))
        assertNotEquals(signature(0, "none"), signature(0, "hal"))
        assertEquals(signature(1, "none"), signature(1, "none", 20))
    }

    private val enabled = CodecSettings(unlockAptxAdaptive = true, preset = PriorityPreset.STOCK_ORDER)
    private val ready = Snapshot(pid = 1, updatedAt = 1, nativeStatus = "state=installed;aptx_ad_ready=1",
        properties = "${SnapdragonGuard.QCOM_BT_SOC}=wcn\n${SnapdragonGuard.COMPANION}=1")

    @Test fun toggleRequiresActiveCompanionAndMissingRegistration() {
        assertTrue(needsBluetoothToggleForAdaptive(enabled, ready, true))
        assertFalse(needsBluetoothToggleForAdaptive(enabled, ready.copy(supportedCodecTypes = "5=AptX-Adaptive"), true))
        assertFalse(needsBluetoothToggleForAdaptive(enabled.copy(unlockAptxAdaptive = false), ready, true))
        assertFalse(needsBluetoothToggleForAdaptive(enabled.copy(masterEnabled = false), ready, true))
        assertFalse(needsBluetoothToggleForAdaptive(enabled, ready, false))
        assertFalse(needsBluetoothToggleForAdaptive(enabled, ready.copy(updatedAt = 0), true))
        assertFalse(needsBluetoothToggleForAdaptive(enabled, ready.copy(nativeStatus = "aptx_ad_ready=0"), true))
    }

    @Test fun diagnosisAndExportShareOrderedHints() {
        val snapshot = ready.copy(nativeStatus = ready.nativeStatus +
            ";aptx_ad_hal_hits=5;aptx_ad_offload_hits=0;aptx_ad_rate=48000;aptx_ad_avdt_rej_hits=2;" +
            "aptx_ad_last_rej_err=0xc1;aptx_ad_last_rej_param=0x7;aptx_ad_compat_level=1;" +
            "aptx_ad_prs_hits=3;aptx_ad_r22_peer_cap=0", profileDiag = "blockers=multipoint_peer other=1")
        val expected = listOf("bt_toggle_required", "offload_never_started(hal=5,rate=48000)",
            "avdt_rejected(hits=2,err=0xc1,param=0x7,compat=1)", "peer_no_r22_cap",
            "profile_blockers=multipoint_peer")
        assertEquals(expected, DiagnosticReportBuilder.diagnosisHints(enabled, snapshot))
        val report = DiagnosticReportBuilder.build("test", 1, snapshot.reportedProperties, enabled, snapshot, emptyList())
        assertTrue("[Adaptive Diagnosis]\n${expected.joinToString("\n")}\n\n[Multipoint & LE Audio]" in report)
    }

    @Test fun diagnosisUsesEffectiveAdaptivePriority() {
        val healthy = ready.copy(supportedCodecTypes = "5=AptX-Adaptive")
        fun hints(settings: CodecSettings) = DiagnosticReportBuilder.diagnosisHints(settings, healthy)
        val custom = enabled.copy(preset = PriorityPreset.CUSTOM)
        assertEquals(listOf("ok"), hints(enabled))
        assertEquals(listOf("ok"), hints(enabled.copy(preset = PriorityPreset.UNIVERSAL_HQ)))
        assertEquals(listOf("ok"), hints(custom.copy(custom = mapOf(5 to 5001))))
        assertEquals(listOf("adaptive_priority_below_ldac(ad=4201<ldac=5001)"),
            hints(custom.copy(custom = mapOf(5 to 4201))))
        assertEquals(listOf("adaptive_priority_below_aptx(ad=2000<aptx=3001)"),
            hints(custom.copy(custom = mapOf(5 to 2000))))
    }

    @Test fun diagnosisHandlesNativeFailureAndHealthyProfile() {
        val snapshot = ready.copy(nativeStatus = "state=partial;aptx_ad_ready=0;ad_fail_step=hal",
            profileDiag = "dualPlay=true;blockReasons=dual_play_active;")
        assertEquals(listOf("native_adaptive_not_ready(fail=hal)", "profile_blockers=dual_play_active"),
            DiagnosticReportBuilder.diagnosisHints(enabled, snapshot))
        val healthy = ready.copy(profileDiag = "blockers=none", supportedCodecTypes = "5=AptX-Adaptive")
        val settings = enabled.copy(preset = PriorityPreset.CUSTOM)
        assertEquals(listOf("ok"), DiagnosticReportBuilder.diagnosisHints(settings, healthy))
        val report = DiagnosticReportBuilder.build("test", 1, healthy.reportedProperties, settings, healthy, emptyList())
        assertTrue("[Adaptive Diagnosis]\nok\n" in report)
    }
}
