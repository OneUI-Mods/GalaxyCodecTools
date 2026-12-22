package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStoreTest {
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
        assertEquals(96, bluetooth.copy(systemState = "x".repeat(100)).forStorage(previous).systemState.length)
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
}
