package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStoreTest {
    @Test fun onlyTheBetaConsentIsPersistent() {
        val data = android.os.Bundle()
        val initial = settingsFrom(data)
        assertFalse(initial.unlockLhdcv5Beta)
        val saved = initial.copy(unlockLhdcv5Beta = true)
        saved.copy(lhdcv5SwReady = true, lhdcv5Supported = false).writeSettings(
            data::putBoolean, data::putString, data::putInt)
        assertFalse(data.containsKey("lhdcv5SwReady"))
        assertFalse(data.containsKey("lhdcv5Supported"))
        assertEquals(saved, settingsFrom(data))
        val status = "state=installed;gates=0x9;lhdcv5_sw_ready=1"
        assertTrue(CodecPolicy.lhdcv5SoftwareReady(status))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady(status.replace("0x9", "0xf")))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady(status.replace("installed", "waiting_library")))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady(status + "0"))
        assertTrue(CodecPolicy.lhdcv5SoftwareReady("$status;sink_sbc_idx=12"))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady("$status;sink_sbc_idx=11"))
        assertFalse(CodecPolicy.lhdcv5SoftwareReady("$status;lhdcv5_sw_ready=0"))
    }

    @Test fun lhdcBitrateSurvivesStorageProviderAndDiagnostics() {
        val data = android.os.Bundle()
        val defaults = settingsFrom(data)
        assertEquals(LhdcBitrate.AUTO, defaults.lhdcBitrate)
        for (bitrate in LhdcBitrate.entries) {
            val saved = defaults.copy(lhdcBitrate = bitrate, unlockLhdcv5 = false, lowLatencyMode = true)
            saved.writeSettings(data::putBoolean, data::putString, data::putInt)
            assertEquals(bitrate.name, data.getString("lhdcBitrate"))
            assertEquals(saved, settingsFrom(data))
            assertEquals(bitrate.name, DiagnosticReportBuilder.settingsFields(saved)["lhdcBitrate"])
        }
        data.putString("lhdcBitrate", "future_mode")
        assertEquals(LhdcBitrate.AUTO, settingsFrom(data).lhdcBitrate)
    }

    @Test fun moduleVersionSurvivesBundleAndStorageRoundTrip() {
        val previous = Snapshot(pid = 12, updatedAt = 10L, hookReady = true, sinkMode = false)
        assertEquals(0, previous.moduleVersionCode)
        val report = previous.copy(moduleVersionCode = 42)
        val data = report.bundle()
        assertEquals(42, data.getInt("moduleVersionCode"))
        val stored = Snapshot.from(data).forStorage(previous)
        assertTrue(stored.needsWrite(previous))
        assertEquals(report, Snapshot.from(stored.bundle()))

        // バージョンを送らない旧版に戻っても、直前のバージョンを引き継がない。
        data.remove("moduleVersionCode")
        val legacy = Snapshot.from(data).forStorage(stored)
        assertEquals(previous, legacy)
        assertTrue(legacy.needsWrite(stored))
    }

    @Test fun sbcXqSettingsDefaultOffAndRoundTripAcrossAllModes() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, values["preset"] as? String,
            { key, default -> values[key] as? Int ?: default }, sbcXqModeName = values["sbcXqMode"] as? String,
        )
        val defaults = read()
        assertEquals(SbcXqMode.OFF, defaults.sbcXqMode)
        for (mode in SbcXqMode.entries) {
            val saved = defaults.copy(sbcXqMode = mode)
            values.clear()
            saved.copy(sbcXqOffloadSupported = true, sbcXqDynamicOffloadGate = true)
                .writeSettings(values::set, values::set, values::set)
            assertFalse("sbcXqOffloadSupported" in values)
            assertFalse("sbcXqDynamicOffloadGate" in values)
            assertEquals(mode.name, values["sbcXqMode"])
            assertFalse("sbcXqForceSoftware" in values)
            assertEquals(saved, read())
            // 旧版の設定値では実行時のオフロード対応を有効にできない。
            values["sbcXqOffloadSupported"] = true
            values["sbcXqDynamicOffloadGate"] = true
            values["sbcXqForceSoftware"] = false
            assertEquals(saved, read())
            assertEquals(mode == SbcXqMode.OFF, CodecPolicy.isOffloadSupportedCodec(read(), CodecPolicy.CODEC_SBC, true))
        }
        values["sbcXqMode"] = "future_mode"
        values["sbcXqForceSoftware"] = true
        assertEquals(SbcXqMode.OFF, read().sbcXqMode)
        assertFalse(read().sbcXqActive)
    }

    @Test fun extensionsDefaultOffAndRoundTripWithIndependentMasterGates() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, null,
            { key, default -> values[key] as? Int ?: default },
        )
        val defaults = read()
        assertFalse(defaults.hfpLc3Swb || defaults.hfpAptxVoice ||
            defaults.leAudioAuracastHighQuality || defaults.leAudioCodecExtension || defaults.keepHighQualityInVoip)
        assertFalse(CodecSettings().keepHighQualityInVoipActive)
        assertFalse(defaults.disableBluetoothMic)
        assertFalse(CodecSettings().disableBluetoothMicActive)
        for (mask in 0..63) {
            val configured = defaults.copy(hfpLc3Swb = mask and 1 != 0, hfpAptxVoice = mask and 2 != 0,
                leAudioAuracastHighQuality = mask and 4 != 0, leAudioCodecExtension = mask and 8 != 0,
                keepHighQualityInVoip = mask and 16 != 0, disableBluetoothMic = mask and 32 != 0)
            for (master in listOf(true, false)) {
                val saved = configured.copy(masterEnabled = master)
                saved.writeSettings(values::set, values::set, values::set)
                val restored = read()
                assertEquals(saved, restored)
                assertEquals(master && configured.hfpLc3Swb, restored.hfpLc3SwbActive)
                assertEquals(master && configured.hfpAptxVoice, restored.hfpAptxVoiceActive)
                assertEquals(master && configured.leAudioAuracastHighQuality, restored.auracastHighQualityActive)
                assertEquals(master && configured.leAudioCodecExtension, restored.leAudioCodecExtensionActive)
                assertEquals(configured.keepHighQualityInVoip, values["keepHighQualityInVoip"])
                assertEquals(master && configured.keepHighQualityInVoip, restored.keepHighQualityInVoipActive)
                assertEquals(configured.disableBluetoothMic, values["disableBluetoothMic"])
                assertEquals(master && configured.disableBluetoothMic, restored.disableBluetoothMicActive)
                assertFalse(restored.leAudioActive)
            }
        }
    }

    @Test fun hfpStateIsRedactedBoundedAndClearedOnRestart() {
        val previous = Snapshot(pid = 1, updatedAt = 1)
        assertEquals("", previous.hfpState)
        val next = previous.copy(hfpState = "installed;peer=AB:CD:EF:01:02:03;" + "x".repeat(600)).forStorage(previous)
        assertTrue(next.hfpState.startsWith("installed;peer=<MAC>;"))
        assertEquals(256, next.hfpState.length)
        assertTrue(next.needsWrite(previous))
        assertFalse(next.copy(updatedAt = 2).forStorage(next).needsWrite(next))
        assertEquals("", Snapshot(pid = 2).forStorage(next).hfpState)
    }

    @Test fun leAudioSettingsDefaultToObservationAndStayIndependentOfA2dp() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, values["preset"] as? String,
            { key, default -> values[key] as? Int ?: default }, values["leAudioMode"] as? String,
        )
        val defaults = read()
        assertFalse(defaults.leAudioActive)
        assertFalse(defaults.leAudioEnabled)
        assertFalse(defaults.leAudioUnlockOpus)
        assertEquals(LeAudioMode.AUTO, defaults.leAudioMode)
        for (mode in LeAudioMode.entries) {
            val enabled = defaults.copy(leAudioEnabled = true, leAudioUnlockOpus = true, leAudioMode = mode)
            enabled.writeSettings(values::set, values::set, values::set)
            assertEquals(enabled, read())
            assertEquals(mode.name, values["leAudioMode"])
            assertTrue(read().leAudioActive)
            assertFalse(read().unlockOpus)
            assertFalse(read().lowLatencyEnabled)
            assertEquals(CodecPolicy.priorities(defaults), CodecPolicy.priorities(read()))
            enabled.copy(masterEnabled = false).writeSettings(values::set, values::set, values::set)
            assertFalse(read().leAudioActive)
            assertTrue(read().leAudioEnabled)
            assertEquals(mode, read().leAudioMode)
        }
        values["leAudioMode"] = "future_mode"
        assertEquals(LeAudioMode.AUTO, read().leAudioMode)
    }

    @Test fun leAudioStateIsBoundedRedactedAndClearedWithBluetooth() {
        val previous = Snapshot(pid = 1, updatedAt = 1)
        assertEquals("", previous.leAudioState)
        val next = previous.copy(leAudioState = "installed;peer=AB:CD:EF:01:02:03;" + "x".repeat(600)).forStorage(previous)
        assertTrue(next.leAudioState.startsWith("installed;peer=<MAC>;"))
        assertEquals(512, next.leAudioState.length)
        assertTrue(next.needsWrite(previous))
        assertFalse(next.copy(updatedAt = 2).forStorage(next).needsWrite(next))
        assertEquals("", Snapshot(pid = 2).forStorage(next).leAudioState)
    }

    @Test fun bluetoothSnapshotsKeepSystemReportsAcrossProcessRestarts() {
        val previous = Snapshot(pid = 100, systemState = "installed;cfg=4;unmute=3")
        val bluetooth = Snapshot(pid = 101, nativeStatus = "state=installed")
        assertEquals("", bluetooth.systemState)
        assertEquals(previous.systemState, bluetooth.forStorage(previous).systemState)
        val blocked = previous.copy(systemState = "crash_guard")
        assertEquals("crash_guard", bluetooth.forStorage(blocked).systemState)
        assertEquals("crash_guard", blocked.forStorage(previous).systemState)
        assertTrue(blocked.needsWrite(previous))
        assertEquals(SYSTEM_AUDIO_STATE_LIMIT,
            bluetooth.copy(systemState = "x".repeat(SYSTEM_AUDIO_STATE_LIMIT + 1)).forStorage(previous).systemState.length)
    }

    @Test fun aptxLlDefaultsToOffAndRetainsItsOwnPriority() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, null,
            { key, default -> values[key] as? Int ?: default },
        )
        assertFalse(read().unlockAptxLl)
        assertEquals(3501, read().custom[10])
        read().copy(unlockAptxLl = true, custom = read().custom + (10 to 6789))
            .writeSettings(values::set, values::set, values::set)
        assertEquals(true, values["unlockAptxLl"])
        assertTrue(read().unlockAptxLl)
        assertEquals(6789, read().custom[10])
        assertFalse(read().unlockAptxAdaptive)
        assertFalse(read().lowLatencyMode)
    }

    @Test fun lowLatencySurvivesStorageAndBundleRoundTrip() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, values["preset"] as? String,
            { key, default -> values[key] as? Int ?: default },
        )
        fun save(settings: CodecSettings) = settings.writeSettings(values::set, values::set, values::set)

        assertFalse(read().lowLatencyMode)
        assertFalse(read().ultraLowLatencyMode)
        assertTrue(read().fastSampleRateSwitch)
        save(read().copy(fastSampleRateSwitch = false))
        assertEquals(false, values["fastSampleRateSwitch"])
        assertFalse(read().fastSampleRateSwitch)
        val enabled = read().copy(lowLatencyMode = true, ultraLowLatencyMode = true, preset = PriorityPreset.LOW_LATENCY)
        assertFalse(enabled.copy(lowLatencyMode = false).ultraLowLatencyEnabled)
        save(enabled)
        assertEquals(true, values["lowLatencyMode"])
        assertEquals("LOW_LATENCY", values["preset"])
        assertEquals(enabled, read())
        assertTrue(read().lowLatencyEnabled)
        assertTrue(read().ultraLowLatencyEnabled)
        assertEquals(true, values["ultraLowLatencyMode"])
        save(read().copy(masterEnabled = false))
        assertTrue(read().lowLatencyMode)
        assertFalse(read().lowLatencyEnabled)
        assertFalse(read().ultraLowLatencyEnabled)
        assertFalse(read().fastSampleRateSwitch)
        save(read().copy(lowLatencyMode = false, fastSampleRateSwitch = true))
        assertTrue(read().fastSampleRateSwitch)
        assertFalse(read().lowLatencyMode)
    }

    @Test fun lateCodecDiagnosticsCannotReplaceNewConnectionOrSettings() {
        val reports = CodecReportGeneration()
        val disconnected = reports.current
        val connected = reports.advance()
        val settingsChanged = reports.advance()
        var stored = ""
        for (generation in listOf(settingsChanged, connected, disconnected)) {
            val accepted = reports.update(generation) {
                stored = generation.toString()
                true
            }
            assertEquals(generation == settingsChanged, accepted)
        }
        assertEquals(settingsChanged.toString(), stored)
        val order = ReportOrder()
        assertTrue(order.accept(12, 300))
        assertFalse(order.accept(12, 100))
        assertFalse(order.accept(12, 300))
        assertTrue(order.accept(12, 400))
        assertTrue(order.accept(13, 10))
    }
}
