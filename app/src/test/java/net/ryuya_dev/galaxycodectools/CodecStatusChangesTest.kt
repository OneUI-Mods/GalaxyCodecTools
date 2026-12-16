package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CodecStatusChangesTest {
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
}
