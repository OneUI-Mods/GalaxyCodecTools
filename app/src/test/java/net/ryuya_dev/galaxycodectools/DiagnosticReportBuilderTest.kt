package net.ryuya_dev.galaxycodectools

import java.time.ZonedDateTime
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DiagnosticReportBuilderTest {
    @Test fun startRejectionAndLocalFailureRemainDistinctAndTransient() {
        val fields = "rva_start_rej=0x123;avdt_start_rej_hits=2;rva_avdt_start_req=0x456;" +
            "avdt_start_req_fail=3;avdt_last_start_req_rc=257"
        val status = "state=installed;rva_offload_rsp=0x0;$fields"
        val events = "1 10ms AVDT_START_REJ data=1\n2 11ms AVDT_START_REQ rc=257\n3 12ms AVDT_REJ null"
        val snapshot = Snapshot(pid = 1, nativeStatus = status, nativeEvents = events)
        assertEquals("state=installed", status.persistentStatus())
        assertEquals("3 12ms AVDT_REJ null", events.persistentEvents())
        assertEquals(listOf("avdt_start_rejected(hits=2)", "avdt_start_req_failed(fail=3,rc=257)"),
            DiagnosticReportBuilder.diagnosisHints(CodecSettings(), snapshot))
        val report = DiagnosticReportBuilder.build("test", 93, emptyMap(), CodecSettings(), snapshot, emptyList())
        for (field in fields.split(';')) assertTrue(field in report.lines())
        assertEquals(listOf("ok"), DiagnosticReportBuilder.diagnosisHints(CodecSettings(),
            snapshot.copy(nativeStatus = "avdt_start_rej_hits=0;avdt_start_req_fail=0")))
    }

    @Test fun softwareLhdcSeparatesFirmwareConsentReadinessAndEncodedFrames() {
        val settings = CodecSettings(unlockLhdcv5Beta = true)
        val snapshot = Snapshot(pid = 12, nativeStatus = "state=installed;gates=0x9;lhdcv5_sw_ready=1;" +
            "lhdcv5_sw_frames=123;lhdcv5_sw_rate=48000;rva_offload_rsp=0x30",
            supportedCodecTypes = "7=SSC,8=SSC UHQ,11=LHDC V5", prioritiesSummary = "7=8001,11=5002",
            offloadingSummary = "7=8001,11=5002").forStorage(Snapshot(pid = 12))
        val report = DiagnosticReportBuilder.build("test", 12, emptyMap(), settings, snapshot, emptyList())
        assertTrue("unlockLhdcv5Beta=true" in report)
        assertTrue("lhdcv5_sw_frames=123" in report && "lhdcv5_sw_rate=48000" in report)
        assertEquals(setOf(8, 9, 11), snapshot.a2dpEvidence.supported)
        val entry = CodecCatalog.entries.first { it.index == 7 }
        assertEquals(CodecState.UNLOCKED_SW, CodecCatalog.state(entry, snapshot))
        for (name in listOf("LHDC V5", "LHDCv5", "LHDC-V5")) {
            val early = snapshot.copy(supportedCodecTypes = "7=$name,7=SSC")
            assertEquals(setOf(8, 11), early.a2dpEvidence.supported)
            assertFalse("lhdcv5_sw_bt_toggle_required" in DiagnosticReportBuilder.diagnosisHints(settings, early))
            assertEquals(CodecState.UNLOCKED_SW, CodecCatalog.state(entry, early))
        }
        val pending = snapshot.copy(supportedCodecTypes = "7=SSC")
        assertTrue("lhdcv5_sw_bt_toggle_required" in DiagnosticReportBuilder.diagnosisHints(settings, pending))
        assertEquals(CodecState.DISABLED, CodecCatalog.state(entry, pending))
        val stock = pending.copy(nativeStatus = "state=installed;gates=0xf")
        assertFalse(DiagnosticReportBuilder.diagnosisHints(settings, stock).any { it.startsWith("lhdcv5_sw") })
    }

    @Test fun sbcXqSettingsAndMeasurementsSurviveSnapshotStorage() {
        val settings = CodecSettings(sbcXqMode = SbcXqMode.XQ_551)
        val status = "sbc_xq_ready=1;sbc_xq_sw_ready=1;sbc_xq_mode=3;sbc_xq_target_bp=47;" +
            "sbc_xq_hal_bp=38;sbc_xq_hal_mtu=663;sbc_xq_sw_bp=47;sbc_xq_kbps=552;sbc_xq_fb=0;sbc_xq_reason=applied;" +
            "rva_sbc_setcfg=0x100;rva_sbc_enc_init=0x96bff8"
        val events = "1 10ms SBC_XQ_CFG bp=47"
        val snapshot = Snapshot(pid = 1, nativeStatus = "$status;rva_offload_rsp=0x110", nativeEvents = events)
            .forStorage(Snapshot(pid = 1))
        assertEquals(status, snapshot.nativeStatus)
        assertEquals(events, snapshot.nativeEvents)
        val report = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings, snapshot, emptyList())
        val fields = report.substringAfter("[CodecSettings]").substringBefore("[Snapshot]").lines()
        assertTrue("sbcXqMode=XQ_551" in fields)
        assertFalse(fields.any { it.startsWith("sbcXqForceSoftware=") })
        val observations = report.substringAfter("[Snapshot]").lines()
        for (field in status.split(';')) assertTrue(field, field in observations)
    }

    private val time = ZonedDateTime.parse("2026-01-02T03:04:05+09:00")

    @Test fun reportIncludesSavedExtensionsAndSeparateObservedState() {
        val settings = CodecSettings(hfpLc3Swb = true, hfpAptxVoice = true,
            leAudioAuracastHighQuality = true, leAudioCodecExtension = true)
        val snapshot = Snapshot(pid = 1, hfpState = "partial;activeSwb=lc3_swb",
            leAudioState = "installed;auracast=true;codecExt=true",
            nativeStatus = "state=partial;aptx_voice_prop_hits=2;le_codec_ext_prop_hits=3;rva_offload_rsp=0x10")
        val lines = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings,
            snapshot.forStorage(Snapshot(pid = 1)), emptyList()).lines()
        for (key in listOf("hfpLc3Swb", "hfpAptxVoice", "leAudioAuracastHighQuality", "leAudioCodecExtension")) {
            assertTrue("$key=true" in lines)
        }
        assertTrue("hfpState=partial;activeSwb=lc3_swb" in lines)
        assertTrue("leAudioState=installed;auracast=true;codecExt=true" in lines)
        assertTrue("aptx_voice_prop_hits=2" in lines)
        assertTrue("le_codec_ext_prop_hits=3" in lines)
    }

    @Test fun leAudioSettingsAndObservedCodecAppearSeparatelyInReport() {
        val settings = CodecSettings(leAudioEnabled = true, leAudioUnlockOpus = true, leAudioMode = LeAudioMode.LOW_LATENCY)
        val state = "installed;group=1;out=LC3/48k/16b/10ms/120B(96kbps);mode=LOW_LATENCY;ingame=true"
        val snapshot = Snapshot(pid = 1, leAudioState = "$state;peer=01:23:45:67:89:AB", profileDiag = "leActive=true;")
        val text = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings, snapshot, emptyList())
        val fields = text.substringAfter("[CodecSettings]").substringBefore("[Snapshot]").lines()
        assertTrue("leAudioEnabled=true" in fields)
        assertTrue("leAudioUnlockOpus=true" in fields)
        assertTrue("leAudioMode=LOW_LATENCY" in fields)
        assertTrue("unlockOpus=false" in fields)
        assertTrue("leAudioState=$state;peer=<MAC>" in text.substringAfter("[Snapshot]").lines())
        assertTrue("[Multipoint & LE Audio]\nleActive=true;" in text)
    }

    @Test fun bluetoothSnoopWarningRequiresFullLoggingInTheSnapshot() {
        fun hints(properties: String) = DiagnosticReportBuilder.diagnosisHints(
            CodecSettings(), Snapshot(pid = 1, properties = properties))
        val key = "persist.bluetooth.btsnooplogmode"
        assertEquals(listOf("bt_snoop_log_full"), hints("other=1\n$key=full\nlast=2"))
        for (mode in listOf("filtered", "disabled", "full_extra", "")) {
            assertEquals(listOf("ok"), hints("$key=$mode"))
        }
        assertEquals(listOf("ok"), hints("other.$key=full"))
    }

    @Test fun aptxLlDiagnosticsSeparateNativeFailureFromPendingBluetoothRestart() {
        val enabled = CodecSettings(unlockAptxLl = true)
        assertEquals(true, DiagnosticReportBuilder.settingsFields(enabled)["unlockAptxLl"])
        val failed = Snapshot(pid = 1, updatedAt = 1, nativeStatus = "state=installed;aptx_ll_ready=0;ll_fail_step=loop_patch")
        val ready = failed.copy(nativeStatus = "state=partial;aptx_ll_ready=1;ll_fail_step=none;rva_offload_rsp=0x0")
        val active = ready.copy(supportedCodecTypes = "10=aptX LL")
        fun hints(report: Snapshot) = DiagnosticReportBuilder.diagnosisHints(enabled, report)
        assertEquals(listOf("native_aptx_ll_not_ready(fail=loop_patch)"), hints(failed))
        assertEquals(listOf("aptx_ll_bt_toggle_required"), hints(ready))
        assertEquals(listOf("ok"), hints(active))
        assertTrue(needsBluetoothToggleForAptxLl(enabled, ready))
        assertFalse(needsBluetoothToggleForAptxLl(enabled, failed))
        assertFalse(needsBluetoothToggleForAptxLl(enabled, active))
        assertFalse(needsBluetoothToggleForAptxLl(CodecSettings(), ready))
        assertFalse(needsBluetoothToggleForAptxLl(enabled.copy(masterEnabled = false), ready))
        assertTrue("aptx_ll_ready=1" in ready.nativeStatus.persistentStatus())
        val signature = nativeStateSignature(failed.nativeStatus)
        assertTrue(";aptx_ll_ready=0;ll_fail_step=loop_patch" in signature)
    }

    @Test fun completeReportRedactsEverySection() {
        val mac = "Ab:CD:ef:01:02:03"
        val device = mapOf("Model" to "SM-S928", "One UI" to "6.1", "Fingerprint" to mac,
            "com.android.bluetooth" to "14", "com.android.settings" to "14")
        val settings = CodecSettings(preset = PriorityPreset.CUSTOM, custom = mapOf(4 to 100))
        val snapshot = Snapshot(pid = 42, updatedAt = 100, hookReady = true, snapdragonSupported = true,
            moduleVersionCode = 11,
            nativeStatus = "state=partial;scan_mask=0x3;rva_sup=0x100;opus_hits=2;peer=$mac",
            hooks = "codec.init", missingHooks = "codec.cleanup", properties = "radio=$mac",
            prioritiesSummary = "0=1001", offloadingSummary = "1=2001", supportedCodecTypes = "0=SBC",
            profileDiag = "leActive=true;peer=$mac;", systemState = "installed;cfg=9;unmute=8",
            sinkMode = true, settingsState = "crash_guard", nativeEvents = "1 0ms HOOK $mac\n2 3ms AVDT_RSP")
        val logs = List(400) { "event=$it $mac" }
        val text = DiagnosticReportBuilder.build("0.3.0", 12, device, settings, snapshot, logs, time, Locale.JAPAN)
        for (field in listOf("Galaxy Codec Tools 0.3.0 (12)", "2026-01-02T03:04:05+09:00", "locale=ja-JP",
            "moduleVersionCode=11",
            "Model=SM-S928", "One UI=6.1", "Fingerprint=<MAC>", "com.android.bluetooth=14", "com.android.settings=14",
            "masterEnabled=true", "lowLatencyMode=false", "unlockAptxAdaptive=false", "preset=CUSTOM", "custom={4=100}", "offloadLdac=false", "unlockSinkAac=true",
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
        assertTrue("systemState=installed;cfg=9;unmute=8" in snapshotLines)
        assertFalse(snapshotLines.any { it.startsWith("system_counters=") })
        assertTrue("fastSampleRateSwitch=true" in text.substringAfter("[CodecSettings]").substringBefore("[Snapshot]").lines())
        assertEquals(false, DiagnosticReportBuilder.settingsFields(
            settings.copy(fastSampleRateSwitch = false))["fastSampleRateSwitch"])
        assertTrue("qhs_lossless_support=disabled(opt_in_off;44100hz_is_non_lossless_bredr)" in snapshotLines)
        assertEquals(400, text.lineSequence().count { it.startsWith("event=") })
    }

    @Test fun voipPreferenceAndEachProcessStateSurviveExport() {
        val settings = CodecSettings(masterEnabled = false, keepHighQualityInVoip = true)
        val hfp = HeadsetPolicy.formatStateSummary("installed", false, false, null, 0,
            settings.keepHighQualityInVoipActive, 3)
        val system = formatSystemAudioState("installed", 0, 0, 0, 4, 5, 6)
        val snapshot = Snapshot(pid = 1, hfpState = hfp, systemState = system,
            nativeStatus = "le_voip_ctx_ready=1;le_voip_ctx_hits=7;rva_le_voip_ctx=0x4da5d0;" +
                "rva_le_voip_enc=0x4d9d60;rva_offload_rsp=0x10")
        val lines = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings,
            snapshot.forStorage(Snapshot(pid = 1)), emptyList()).lines()
        assertTrue("keepHighQualityInVoip=true" in lines)
        assertTrue("hfpState=$hfp" in lines && hfp.endsWith(";voipKeepHq=false;voipBlocked=3"))
        assertTrue("systemState=$system" in lines && system.endsWith(";voipSco=4;voipA2dp=5;voipMic=6"))
        assertTrue("le_voip_ctx_ready=1" in lines && "le_voip_ctx_hits=7" in lines)
        assertTrue("rva_le_voip_ctx=0x4da5d0" in lines)
        assertTrue("rva_le_voip_enc=0x4d9d60" in lines)
    }

    @Test fun microphoneSettingAndAppliedPresetsRemainDistinctInDiagnostics() {
        val settings = CodecSettings(disableBluetoothMic = true)
        val max = Long.MAX_VALUE
        val system = formatSystemAudioState("installed", max, max, max, max, max, max,
            btMicOff = true, micPresets = "0,1,5,6,7,9,10")
        assertTrue(system.length <= SYSTEM_AUDIO_STATE_LIMIT)
        val hfp = HeadsetPolicy.formatStateSummary("partial", false, false, null, 0, btMicOff = true, voiceBlocked = 2)
        val le = LeAudioPolicy.formatStateSummary("installed", null, null, emptyList(), LeAudioMode.AUTO, null,
            active = false, btMicOff = true)
        val snapshot = Snapshot(pid = 1, systemState = system, hfpState = hfp, leAudioState = le)
        val lines = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings,
            snapshot.forStorage(Snapshot(pid = 1)), emptyList()).lines()
        assertTrue("disableBluetoothMic=true" in lines)
        assertTrue("keepHighQualityInVoip=false" in lines)
        assertTrue("systemState=$system" in lines && system.endsWith(";btMicOff=true;micPresets=0,1,5,6,7,9,10"))
        assertTrue("hfpState=$hfp" in lines && ";btMicOff=true;voiceBlocked=2" in hfp)
        assertTrue("leAudioState=$le" in lines && ";btMicOff=true" in le)
        assertEquals(false, DiagnosticReportBuilder.settingsFields(CodecSettings())["disableBluetoothMic"])
    }

    @Test fun systemMuteCounterSurvivesStorageAndExport() {
        val max = Long.MAX_VALUE
        assertEquals("installed;cfg=2;unmute=0;nomute=5;voipSco=0;voipA2dp=0;voipMic=0",
            formatSystemAudioState("installed", 2, 0, 5))
        for (status in listOf("installed", "partial")) {
            val state = formatSystemAudioState(status, max, max, max, max, max, max)
            assertEquals("$status;cfg=$max;unmute=$max;nomute=$max;voipSco=$max;voipA2dp=$max;voipMic=$max", state)
            assertTrue(state.length <= SYSTEM_AUDIO_STATE_LIMIT)
            val snapshot = Snapshot(pid = 1, systemState = state).forStorage(Snapshot(pid = 1))
            assertEquals(state, snapshot.systemState)
            val lines = DiagnosticReportBuilder.build("test", 1, emptyMap(), CodecSettings(),
                snapshot, emptyList()).lines()
            assertTrue("systemState=$state" in lines)
            assertEquals("system_counters=cfg:config_delay_shortened unmute:unmute_delay_shortened " +
                "nomute:config_change_mute_suppressed", lines.single { it.startsWith("system_counters=") })
        }
    }

    @Test fun apmUsesLivePropertiesAsAGroupAndFallsBackOnlyWhenAbsent() {
        val key = SnapdragonGuard.APM_FAST_SWITCH
        val state = SnapdragonGuard.APM_FAST_SWITCH_STATE
        val proc = SnapdragonGuard.APM_FAST_SWITCH_PROC
        val report = "$key=1\n$state=active\n$proc=verified"
        fun summary(device: Map<String, String>, properties: String = report) =
            DiagnosticReportBuilder.build("0.3.24", 39, device, CodecSettings(),
                Snapshot(pid = 1, properties = properties), emptyList())
                .substringAfter("[Snapshot]").substringBefore("\n[")
                .lineSequence().single { it.startsWith("apm_fast_switch=") }.substringAfter('=')

        assertEquals("active(proc=verified)", summary(emptyMap()))
        assertEquals("active(proc=verified)", summary(mapOf(key to "1", proc to "verified"), "$key=0"))
        assertEquals("active(proc=unknown)", summary(mapOf(key to "1")))
        assertEquals("state=mount_failed;proc=unpatched_in_proc", summary(mapOf(
            key to "0", state to "mount_failed", proc to "unpatched_in_proc")))
        assertEquals("state=patch_failed;proc=unknown", summary(mapOf(state to "patch_failed")))
        assertEquals("state=unknown;proc=unknown", summary(mapOf(key to "", state to "", proc to "")))
        assertEquals("state=unknown;proc=unknown", summary(emptyMap(), ""))
    }

    @Test fun qhsUsesLivePropertiesBeforeSnapshotAndReportsFallback() {
        val key = SnapdragonGuard.QHS_NVM
        val state = SnapdragonGuard.QHS_NVM_STATE
        val file = SnapdragonGuard.QHS_NVM_FILE
        val snapshot = Snapshot(pid = 1, properties = "$key=1\n$state=active\n$file=gngbtnv20.b3f")
        fun support(device: Map<String, String>) =
            DiagnosticReportBuilder.build("0.3.19", 31, device, CodecSettings(), snapshot, emptyList())
                .lineSequence().single { it.startsWith("qhs_lossless_support=") }.substringAfter('=')
        assertEquals("enabled(bt_nvm_overlay;file=gngbtnv20.b3f)", support(emptyMap()))
        assertEquals("enabled(bt_nvm_overlay;file=current.bin)", support(mapOf(key to "1", file to "current.bin")))
        assertEquals("disabled(opt_in_off;44100hz_is_non_lossless_bredr)", support(mapOf(key to "")))
        for (failure in listOf("patch_failed", "mount_failed", "no_metamodule", "unresolved_nvm",
            "pending_mount", "bt_failed", "auto_rollback")) {
            assertEquals("fallback($failure)", support(mapOf(key to "0", state to failure)))
        }
    }

    @Test fun suggestedFileName() {
        assertEquals("galaxy-codec-tools-diag-20260102-030405.txt", DiagnosticReportBuilder.fileName(time))
    }

    @Test fun savedAdaptiveWithoutRadioDoesNotRecommendRestartingBluetooth() {
        val settings = CodecSettings(unlockAptxAdaptive = true)
        val report = Snapshot(pid = 1, snapdragonSupported = true, nativeStatus = "state=installed;aptx_ad_ready=1",
            properties = "${SnapdragonGuard.COMPANION}=1\n${SnapdragonGuard.APTX_R22}=true")
        assertEquals(listOf("qualcomm_bluetooth_unconfirmed"), DiagnosticReportBuilder.diagnosisHints(settings, report))
        val radio = report.copy(snapdragonSupported = false, properties = "${report.properties}\n${SnapdragonGuard.QCOM_BT_SOC}=wcn")
        assertEquals(listOf("bt_toggle_required"), DiagnosticReportBuilder.diagnosisHints(settings, radio))
    }

    @Test fun livePropertiesControlBothRadioEvidenceAndHints() {
        val settings = CodecSettings(unlockAptxAdaptive = true)
        val report = Snapshot(pid = 1, nativeStatus = "state=installed;aptx_ad_ready=1",
            properties = "${SnapdragonGuard.BT_SNOOP_LOG_MODE}=full\n${SnapdragonGuard.COMPANION_PROC}=unpatched_in_proc")
        val device = mapOf(SnapdragonGuard.QHS_NVM to "1", SnapdragonGuard.BT_SNOOP_LOG_MODE to "filtered",
            SnapdragonGuard.COMPANION_PROC to "verified")
        assertEquals(listOf("bt_toggle_required"), DiagnosticReportBuilder.diagnosisHints(settings, report, device))
        val lines = DiagnosticReportBuilder.build("test", 1, device, settings, report, emptyList()).lines()
        assertTrue("qualcommBluetooth=true" in lines)
        assertTrue("bt_toggle_required" in lines)
        assertFalse("qualcomm_bluetooth_unconfirmed" in lines)
        assertFalse("bt_snoop_log_full" in lines)
        assertFalse("hal_process_unpatched" in lines)
        val old = report.copy(properties = "${SnapdragonGuard.QHS_NVM}=1")
        val inactive = mapOf(SnapdragonGuard.QHS_NVM to "")
        val current = DiagnosticReportBuilder.build("test", 1, inactive, settings, old, emptyList()).lines()
        assertTrue("qualcommBluetooth=false" in current)
        assertTrue("qualcomm_bluetooth_unconfirmed" in current)
    }

    @Test fun adaptiveDiagnosticsIncludeCompanionAndNativeCounters() {
        val props = mapOf("debug.galaxycodectools.aptx_ad_hal" to "1", SnapdragonGuard.QCOM_BT_SOC to "wcn")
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

    @Test fun playbackHintsUseOnlyObservedStagesAndRetainOldReports() {
        val base = "aptx_ad_hal_hits=16;aptx_ad_rate=48000;aptx_ad_offload_hits=0"
        fun hints(extra: String) = DiagnosticReportBuilder.diagnosisHints(CodecSettings(),
            Snapshot(pid = 1, nativeStatus = "$base;$extra"))
        val old = "offload_never_started(hal=16,rate=48000)"
        assertEquals(listOf(old), hints(""))
        assertEquals(listOf(old), hints("rva_hal_start_req=0x0;hal_start_req_hits=0;rva_a2dp_started=0x0"))
        assertEquals(listOf(old), hints("rva_hal_start_req=0x100;hal_start_req_hits=1;rva_a2dp_started=0x0;a2dp_started_hits=0"))
        fun stage(request: Int, started: Int, offload: Int, expected: String) {
            val fields = "rva_hal_start_req=0x80c724;rva_a2dp_started=0x67c770;hal_start_req_hits=$request;" +
                "a2dp_started_hits=$started;offload_req_hits=$offload"
            assertEquals(listOf("offload_never_started(hal=16,rate=48000,stage=$expected)"), hints(fields))
        }
        stage(0, 0, 0, "no_hal_start_req")
        stage(1, 0, 0, "no_a2dp_started")
        stage(1, 1, 0, "no_offload_req")
        stage(1, 1, 1, "skipped_in_offload_req")
        stage(0, 1, 1, "skipped_in_offload_req")
        val failures = hints("hal_start_ses_fail=2;hal_start_ses_last_rc=-22;hal_upd_cfg_fail=1;" +
            "offload_rsp_fail=3;offload_rsp_last_status=0x12;offload_rsp_last_subop=1;" +
            "a2dp_started_fail=4;a2dp_started_last_status=5;aptx_ad_offload_hits=1")
        assertEquals(listOf("hal_start_session_failed(fail=2,rc=-22)", "hal_update_config_failed(fail=1)",
            "offload_vsc_rejected(fail=3,st=0x12,sub=1)", "avdtp_start_failed(fail=4,st=5)"), failures)
    }

    @Test fun sessionFailureIncludesOnlyObservedFields() {
        val base = "hal_start_ses_fail=3;hal_start_ses_last_rc=-71"
        fun hints(status: String, process: String = "") = DiagnosticReportBuilder.diagnosisHints(CodecSettings(),
            Snapshot(pid = 1, nativeStatus = status, properties = "other=1\n${SnapdragonGuard.COMPANION_PROC}=$process"))
        assertEquals(listOf("ldac_hal_start_session_failed(fail=3,rc=-71,ses=2,atag=1,ctype=5,stag=2)"),
            hints("$base;hal_start_ses_type=2;hal_start_ses_atag=1;hal_start_ses_ctype=5;hal_start_ses_stag=2"))
        assertEquals(listOf("ok"), hints("hal_start_ses_fail=0;hal_start_ses_last_rc=-16;hal_start_ses_ctype=5"))
        assertEquals(listOf("hal_process_unpatched"), hints("", "unpatched_in_proc"))
        assertEquals(listOf("hal_process_unpatched",
            "hal_start_session_failed(fail=3,rc=-71,ses=2,atag=1,ctype=8,stag=4,proc=unpatched_in_proc)"),
            hints("$base;hal_start_ses_type=2;hal_start_ses_atag=1;hal_start_ses_ctype=8;hal_start_ses_stag=4",
                "unpatched_in_proc"))
        assertEquals(listOf("hal_start_session_failed(fail=3,rc=-71,atag=0)"),
            hints("$base;hal_start_ses_type=-1;hal_start_ses_atag=0;hal_start_ses_ctype=;hal_start_ses_stag=-1", "none"))
        assertEquals(listOf("hal_start_session_failed(fail=3,rc=-71,proc=verified)"),
            hints("$base;aptx_ad_hal_proc=verified"))
    }

    @Test fun ultraLatencyHintTracksTheLastFallback() {
        fun hints(ll: Int) = DiagnosticReportBuilder.diagnosisHints(CodecSettings(),
            Snapshot(pid = 1, nativeStatus = "aptx_ad_ull_fb=1;aptx_ad_ll_fb=$ll"))
        assertTrue("adaptive_ull_fallback_to_ll" in hints(0))
        assertFalse("adaptive_ull_fallback_to_ll" in hints(1))
    }

    @Test fun lowLatencyFallbackAppearsInExportAndHints() {
        val settings = CodecSettings(lowLatencyMode = true)
        val snapshot = Snapshot(pid = 1, nativeStatus = "aptx_ad_ll_fb=1")
        assertEquals(listOf("adaptive_ll_fallback_to_hq(st=0x0)"),
            DiagnosticReportBuilder.diagnosisHints(settings, snapshot))
        val report = DiagnosticReportBuilder.build("test", 1, emptyMap(), settings,
            snapshot.copy(nativeStatus = "aptx_ad_ll_fb=1;qti_mode_last_status=0xc"), emptyList())
        assertTrue("lowLatencyMode=true" in report.lines())
        assertTrue("adaptive_ll_fallback_to_hq(st=0xc)" in report.lines())
    }

    @Test fun playbackDiagnosticsStayOutOfAutomaticWrites() {
        val previous = Snapshot(pid = 1, updatedAt = 1, nativeStatus = "state=installed",
            nativeEvents = "1 0ms HOOK\n2 1ms AD_CFG")
        val playback = previous.copy(updatedAt = 2,
            nativeStatus = "state=installed;rva_offload_rsp=0x123;offload_rsp_fail=2;hal_start_ses_fail=1;" +
                "rva_btm_vsc=0x9ea488;qti_offload_start_hits=1;qti_offload_start_fail=0;" +
                "qti_offload_stop_hits=1;qti_offload_last_status=0x0;" +
                "aptx_ad_ll_req=1;aptx_ad_ll_active=0;aptx_ad_ll_fb=1;aptx_ad_ll_fb_hits=1;qti_mode_last_status=0xc;" +
                "aptx_ad_ull_fb=1;std_offload_ll_hits=1;std_offload_ll_fb=1;std_offload_ll_fb_hits=1;" +
                "hal_upd_cfg_atag=1;hal_start_ses_ctype=8;hal_start_ses_hz=48000;ldac_hal_fb_hits=1",
            nativeEvents = "2 1ms AD_CFG\n3 2ms HAL_START_SES rc=-1\n4 3ms OFFLOAD_RSP op=0001" +
                "\n5 4ms QTI_START rate=1 mtu=1012\n6 5ms QTI_START_RSP st=00\n7 6ms QTI_STOP_RSP st=00\n8 7ms LDAC_HAL_FB q=3->0" +
                "\n9 8ms QTI_MODE_RSP st=0c\n10 9ms AD_LL_FB reason=vsc_mode st=0c" +
                "\n11 10ms AD_ULL_FB reason=vsc_mode st=0c\n12 11ms STD_LL_OK max_lat=60\n13 12ms STD_LL_FB st=12")
        val report = DiagnosticReportBuilder.build("0.3.14", 26, emptyMap(), CodecSettings(), playback,
            emptyList(), time, Locale.JAPAN)
        assertTrue(report.lines().contains("rva_btm_vsc=0x9ea488"))
        assertFalse(playback.forStorage(previous).needsWrite(previous))
        assertFalse(playback.copy(nativeEvents = "5 4ms HAL_UPD_CFG ok=0").forStorage(previous).needsWrite(previous))
        assertTrue(playback.copy(nativeEvents = playback.nativeEvents + "\n5 5ms AVDT_REJ").forStorage(previous).needsWrite(previous))
        assertEquals(listOf("state=installed"), nativeInitLines(playback.nativeStatus))
        val changes = CodecStatusChanges()
        assertEquals("state=installed", changes.nativeChanges(playback.nativeStatus))
        assertEquals(listOf("2 1ms AD_CFG"), changes.recentEvents(playback.nativeEvents))
        changes.changed(null, emptyList(), 0, 0, previous.nativeStatus)
        assertEquals(null, changes.changed(null, emptyList(), 0, 0, playback.nativeStatus))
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
