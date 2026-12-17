package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ConfigStoreTest {
    @Test fun lowLatencySurvivesStorageAndBundleRoundTrip() {
        val values = mutableMapOf<String, Any>()
        fun read() = readCodecSettings(
            { key, default -> values[key] as? Boolean ?: default }, values["preset"] as? String,
            { key, default -> values[key] as? Int ?: default },
        )
        fun save(settings: CodecSettings) = settings.writeSettings(values::set, values::set, values::set)

        assertFalse(read().lowLatencyMode)
        assertFalse(read().ultraLowLatencyMode)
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
        save(read().copy(lowLatencyMode = false))
        assertFalse(read().lowLatencyMode)
    }
}
