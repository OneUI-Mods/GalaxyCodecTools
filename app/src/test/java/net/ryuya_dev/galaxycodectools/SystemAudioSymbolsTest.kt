package net.ryuya_dev.galaxycodectools

import android.os.Handler
import android.os.Looper
import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable
import java.lang.reflect.Modifier

class SystemAudioSymbolsTest {
    private class BtDeviceInfo(private val mProfile: Int)
    private class InvalidBtDeviceInfo(private val mProfile: Long)
    private class StaticBtDeviceInfo {
        companion object { const val mProfile = 2 }
    }
    private class OtherInfo(private val mProfile: Int)

    private abstract class Inventory {
        private fun updateCodec() = Unit
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int, codec: Int) = 500
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int, codec: Int, source: String) = 500
        fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Long) = 500L
        fun onBluetoothDeviceConfigChange(info: InvalidBtDeviceInfo) = 500
        fun onBluetoothDeviceConfigChange(info: StaticBtDeviceInfo) = 500
        fun onBluetoothDeviceConfigChange(info: OtherInfo) = 500
        abstract fun onBluetoothDeviceConfigChange(info: BtDeviceInfo): Int

        companion object {
            @JvmStatic fun onBluetoothDeviceConfigChange(info: BtDeviceInfo, event: Int) = 500
        }
    }

    private class Broker {
        private fun sendIMsg(msg: Int) = Unit
        private fun sendLMsg(msg: Int, obj: Any?) = sendIILMsg(msg, 0, 0, 0, obj, 0)
        private fun sendLMsgNoDelay(msg: Int, obj: Any?) = sendLMsg(msg, obj)
        private fun sendMsgNoDelay(msg: Int) = sendIMsg(msg)
        private fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: Any?, delay: Int) = Unit
        fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: String?, delay: Int) = Unit
        fun sendIILMsg(msg: Int, mode: Int, arg1: Int, arg2: Int, obj: Any?, delay: Long) = Unit
        private fun messageMutesMusic(msg: Int) = true
        fun messageMutesMusic(msg: Long) = false
        private fun checkMessagesMuteMusic(msg: Int) = Unit
        fun checkMessagesMuteMusic(msg: Int, force: Boolean) = Unit

        companion object {
            private const val MSG_CHECK_MUTE_MUSIC = 47
            private const val MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE = 53
            private const val MSG_L_SET_WIRED_DEVICE_CONNECTION_STATE = 58
            private const val MSG_L_SET_BT_ACTIVE_DEVICE = 61
            private const val MSG_L_SET_MODE_OWNER = 65
            private const val MSG_RESTORE_DEVICES = 71
            private const val MSG_L_SET_BT_DUAL_MODE = 2800
        }

        class BrokerHandler(looper: Looper) : Handler(looper) {
            override fun handleMessage(msg: Message) = Unit
            private fun dispatch() = Unit
        }

        abstract class VendorHandler(looper: Looper) : Handler(looper) {
            fun forward() = Unit
            abstract fun pending()
        }

        class Unrelated {
            fun handleMessage(message: Message) = Unit
        }
    }

    private class InlinedBroker {
        fun messageMutesMusic(msg: Int): Boolean? = true
        fun checkMessagesMuteMusic(msg: Int?) = Unit
    }

    private abstract class InvalidBroker {
        private val MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE = 53
        abstract fun messageMutesMusic(msg: Int): Boolean
        fun checkMessagesMuteMusic(msg: Int) = true
    }

    private class StaticBroker {
        companion object {
            private const val MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE = 53L
            @JvmStatic fun messageMutesMusic(msg: Int) = true
            @JvmStatic fun checkMessagesMuteMusic(msg: Int) = Unit
        }
    }

    private fun symbolsFor(broker: Class<*>) = SystemAudioSymbols(object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.server.audio.AudioDeviceInventory" -> Inventory::class.java
            "com.android.server.audio.AudioDeviceBroker" -> broker
            "com.android.server.audio.AudioDeviceBroker\$BrokerHandler" -> Broker.BrokerHandler::class.java
            else -> super.loadClass(name)
        }
    })

    private val symbols = symbolsFor(Broker::class.java)

    @Test fun micRouteChangesPreferVendorFieldsAndReplaceOnlyMissingConstants() {
        assertEquals(71, symbols.restoreDevicesMessage)
        assertEquals(setOf(71, 58, 61, 10, 65, 17, 22, 49, 63, 2800), symbols.micRouteMessages())
        val inlined = symbolsFor(InlinedBroker::class.java)
        assertEquals(1, inlined.restoreDevicesMessage)
        assertEquals(setOf(1, 2, 7, 10, 16, 17, 22, 49, 63, 2765), inlined.micRouteMessages())
    }

    @Test fun deoptimizesEveryConcreteBrokerHandlerAndInventoryMemberOnce() {
        val expected = mutableSetOf<Executable>()
        for (type in listOf(Broker::class.java, Broker.BrokerHandler::class.java,
            Broker.VendorHandler::class.java, Inventory::class.java)) {
            expected.addAll(type.declaredConstructors)
            type.declaredMethods.filterTo(expected) {
                !Modifier.isAbstract(it.modifiers) && !Modifier.isNative(it.modifiers)
            }
        }
        val targets = symbols.deoptimizeTargets()
        assertEquals(expected, targets.toSet())
        assertEquals(expected.size, targets.size)
        assertFalse(targets.any { Modifier.isAbstract(it.modifiers) })
        assertFalse(targets.any { it.declaringClass == Broker.Unrelated::class.java })
    }

    @Test fun bindsOnlyConcreteIntOverloadsWithAnIntegerProfile() {
        val bindings = symbols.configChanges()
        assertEquals(listOf(3, 4), bindings.map { it.first.parameterCount })
        for ((_, field) in bindings) {
            assertEquals(2, field.getInt(BtDeviceInfo(2)))
            assertEquals(22, field.getInt(BtDeviceInfo(22)))
        }
    }

    @Test fun onlyOutermostChangeShortensDelayAcrossDelegatedOverloads() {
        val guard = ConfigChangeGuard()
        val delays = mutableListOf<Int>()
        fun change(proceed: () -> Any?) = guard.intercept(proceed) { original ->
            delays.add(original)
            1
        }
        assertEquals(1, change {
            assertEquals(500, change { 500 })
            300
        })
        assertEquals(listOf(300), delays)
    }

    @Test fun failedOuterChangeSkipsAdjustmentAndReleasesGuardForNextChange() {
        val guard = ConfigChangeGuard()
        var hits = 0
        fun change(proceed: () -> Any?) = guard.intercept(proceed) {
            hits++
            1
        }
        assertEquals(-1, change {
            change { 500 }
            -1
        })
        assertEquals(0, change { error("失敗") })
        assertEquals(0, hits)
        assertEquals(1, change { 500 })
        assertEquals(1, hits)
    }

    @Test fun failedAdjustmentPreservesOriginalDelayWithoutRetry() {
        val guard = ConfigChangeGuard()
        var calls = 0
        assertEquals(500, guard.intercept({ calls++; 500 }) { error("短縮失敗") })
        assertEquals(1, calls)
        assertEquals(1, guard.intercept({ 500 }) { 1 })
    }

    @Test fun matchesExactSendSignatureAndUsesVendorMessageId() {
        val int = Integer.TYPE
        assertEquals(Broker::class.java.getDeclaredMethod("sendIILMsg", int, int, int, int, Any::class.java, int),
            symbols.sendMessage())
        assertEquals(47, symbols.checkMuteMusic())
        assertEquals(Broker.BrokerHandler::class.java.getDeclaredMethod("handleMessage", Message::class.java),
            symbols.brokerHandler())
    }

    @Test fun matchesPrivateMuteMethodsAndUsesVendorConfigChangeId() {
        assertEquals(Broker::class.java.getDeclaredMethod("messageMutesMusic", Integer.TYPE),
            symbols.messageMutesMusic())
        assertEquals(Broker::class.java.getDeclaredMethod("checkMessagesMuteMusic", Integer.TYPE),
            symbols.checkMessagesMuteMusic())
        assertEquals(53, symbols.configChangeMessage())
    }

    @Test fun ignoresIncompatibleMuteMethodsAndFallsBackForMissingOrInvalidFields() {
        for (broker in listOf(InlinedBroker::class.java, InvalidBroker::class.java, StaticBroker::class.java)) {
            val candidate = symbolsFor(broker)
            assertNull(candidate.messageMutesMusic())
            assertNull(candidate.checkMessagesMuteMusic())
            assertEquals(11, candidate.configChangeMessage())
        }
    }

    @Test fun missingFrameworkSymbolsAreSafe() {
        val missing = SystemAudioSymbols(object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> = throw NoClassDefFoundError(name)
        })
        assertEquals(35, missing.checkMuteMusic())
        assertEquals(11, missing.configChangeMessage())
        assertNull(missing.messageMutesMusic())
        assertNull(missing.checkMessagesMuteMusic())
        assertNull(missing.startBluetoothSco())
        assertNull(missing.defaultCommunicationDevice())
        assertNull(missing.updateCommunicationRoute())
        assertTrue(missing.configChanges().isEmpty())
        assertEquals(null, missing.sendMessage())
        assertEquals(null, missing.brokerHandler())
        assertTrue(missing.deoptimizeTargets().isEmpty())
    }
}
