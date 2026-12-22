package net.ryuya_dev.galaxycodectools

import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemAudioSymbolsTest {
    private class BtDeviceInfo(private val mProfile: Int)
    private class InvalidBtDeviceInfo(private val mProfile: Long)
    private class OtherInfo(private val mProfile: Int)

    private abstract class Inventory {
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int, codec: Int) = 500
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int, codec: Int, source: String) = 500
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Long) = 500L
        fun onBluetoothDeviceConfigChange(info: InvalidBtDeviceInfo) = 500
        fun onBluetoothDeviceConfigChange(info: OtherInfo) = 500
        abstract fun onBluetoothDeviceConfigChange(info: BtDeviceInfo): Int

        companion object {
            @JvmStatic fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int) = 500
        }
    }

    private class Broker {
        private fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: Any?, delay: Int) = Unit
        fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: String?, delay: Int) = Unit
        fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: Any?, delay: Long) = Unit

        companion object {
            private const val MSG_CHECK_MUTE_MUSIC = 47
        }

        class BrokerHandler {
            fun handleMessage(message: Message) = Unit
        }
    }

    private val symbols = SystemAudioSymbols(object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.server.audio.AudioDeviceInventory" -> Inventory::class.java
            "com.android.server.audio.AudioDeviceBroker" -> Broker::class.java
            "com.android.server.audio.AudioDeviceBroker\$BrokerHandler" -> Broker.BrokerHandler::class.java
            else -> super.loadClass(name)
        }
    })

    @Test fun bindsOnlyConcreteIntOverloadsWithAnIntegerProfile() {
        val bindings = symbols.configChanges()
        assertEquals(listOf(3, 4), bindings.map { it.first.parameterCount })
        for ((_, field) in bindings) {
            assertEquals(2, field.getInt(BtDeviceInfo(2)))
            assertEquals(22, field.getInt(BtDeviceInfo(22)))
        }
    }

    @Test fun matchesExactSendSignatureAndUsesVendorMessageId() {
        val int = Integer.TYPE
        assertEquals(Broker::class.java.getDeclaredMethod("sendIILMsg", int, int, int, int, Any::class.java, int),
            symbols.sendMessage())
        assertEquals(47, symbols.checkMuteMusic())
        assertEquals(Broker.BrokerHandler::class.java.getDeclaredMethod("handleMessage", Message::class.java),
            symbols.brokerHandler())
    }

    @Test fun missingFrameworkSymbolsAreSafe() {
        val missing = SystemAudioSymbols(object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> = throw NoClassDefFoundError(name)
        })
        assertEquals(35, missing.checkMuteMusic())
        assertTrue(missing.configChanges().isEmpty())
        assertEquals(null, missing.sendMessage())
        assertEquals(null, missing.brokerHandler())
    }
}
