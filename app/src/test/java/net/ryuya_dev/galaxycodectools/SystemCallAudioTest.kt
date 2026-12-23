package net.ryuya_dev.galaxycodectools

import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SystemCallAudioTest {
    private class Attribution(val uid: Int = 10123)
    private class ModeOwner(var mMode: Int = 3, var mUid: Int = 10123)
    private class Device(val mDeviceType: Int, val mDeviceAddress: String, val mDeviceName: String)
    private class Attributes(val type: Int, val address: String, val name: String) {
        constructor(role: Int, type: Int, address: String) : this(type, address, "") {
            check(role == ROLE_INPUT)
        }
        companion object { const val ROLE_INPUT = 1 }
    }

    private class Inventory {
        var device: Device? = null
        var otherOutput: Device? = null
        var input: Device? = null
        fun getFirstConnectedDeviceOfTypes(types: Set<Int>) = device?.takeIf { it.mDeviceType in types }
            ?: otherOutput?.takeIf { it.mDeviceType in types }
            ?: input?.takeIf { it.mDeviceType in types }
    }

    private class Broker {
        val mAudioModeOwner = ModeOwner()
        val mDeviceInventory = Inventory()
        var mPreferredCommunicationDevice: Attributes? = null
        var scoRequested = false
        val requestedTypes = mutableListOf<Int>()
        private fun isDeviceRequestedForCommunication(type: Int): Boolean {
            requestedTypes.add(type)
            return type == 7 && scoRequested
        }
        private fun preferredCommunicationDevice(): Attributes? = mPreferredCommunicationDevice
        fun preferredCommunicationDevice(type: Int): Attributes? = null
        private fun getDefaultCommunicationDevice(): Attributes? = null
        private fun updateCommunicationRoute(source: String) = Unit
        fun updateCommunicationRoute(source: Int) = true
    }

    private class IncompatibleBroker {
        fun preferredCommunicationDevice() = 7
    }

    private class BrokerHandler(private val enclosing: Broker) {
        fun handleMessage(message: Message) = Unit
        companion object { @JvmField val other = Broker() }
    }

    private class Helper(val mDeviceBroker: Broker) {
        fun startBluetoothSco(reason: String, source: Attribution) = true
        fun startBluetoothSco(reason: String, source: Any) = false
    }

    private object AudioSystem {
        val changes = mutableListOf<Boolean>()
        val operations = mutableListOf<Pair<Int, Boolean>>()
        var failingPreset: Int? = null
        var result = 0
        @JvmStatic fun setDevicesRoleForCapturePreset(preset: Int, role: Int, devices: List<Attributes>): Int {
            check(role == 1 && devices.single().type == 15 && devices.single().address.isEmpty())
            operations.add(preset to true)
            changes.add(true)
            return if (preset == failingPreset) -1 else result
        }
        @JvmStatic fun clearDevicesRoleForCapturePreset(preset: Int, role: Int): Int {
            check(role == 1)
            operations.add(preset to false)
            changes.add(false)
            return if (preset == failingPreset) -1 else result
        }
    }

    @Before fun resetAudioSystem() {
        AudioSystem.changes.clear()
        AudioSystem.operations.clear()
        AudioSystem.result = 0
        AudioSystem.failingPreset = null
    }

    private fun loaderFor(broker: Class<*>) = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.server.audio.AudioDeviceBroker" -> broker
            "com.android.server.audio.AudioDeviceBroker\$BrokerHandler" -> BrokerHandler::class.java
            "com.android.server.audio.BtHelper" -> Helper::class.java
            "android.content.AttributionSource" -> Attribution::class.java
            "android.media.AudioDeviceAttributes" -> Attributes::class.java
            "android.media.AudioSystem" -> AudioSystem::class.java
            else -> super.loadClass(name)
        }
    }

    private val loader = loaderFor(Broker::class.java)

    @Test fun resolvesOnlyExpectedOverloadsAndDeoptimizesHelper() {
        val symbols = SystemAudioSymbols(loader)
        val start = Helper::class.java.getDeclaredMethod("startBluetoothSco", String::class.java, Attribution::class.java)
        assertEquals(start, symbols.startBluetoothSco())
        assertTrue(start in symbols.deoptimizeTargets())
        assertEquals(Broker::class.java.getDeclaredMethod("getDefaultCommunicationDevice"),
            symbols.defaultCommunicationDevice())
        assertEquals(Broker::class.java.getDeclaredMethod("preferredCommunicationDevice"),
            symbols.preferredCommunicationDevice())
        assertEquals(Broker::class.java.getDeclaredMethod("updateCommunicationRoute", String::class.java),
            symbols.updateCommunicationRoute())
    }

    @Test fun skipsMissingOrIncompatiblePreferredDeviceMethods() {
        assertNull(SystemAudioSymbols(loaderFor(Any::class.java)).preferredCommunicationDevice())
        assertNull(SystemAudioSymbols(loaderFor(IncompatibleBroker::class.java)).preferredCommunicationDevice())
    }

    @Test fun brokerHandlerUsesTheEnclosingInstanceRegardlessOfFieldName() {
        val symbols = SystemAudioSymbols(loader)
        val handler = requireNotNull(symbols.brokerHandler())
        val field = requireNotNull(symbols.outerBrokerField(handler))
        val broker = Broker()
        assertSame(broker, field.get(BrokerHandler(broker)))
    }

    @Test fun requestedAndManagedScoPreferA2dpThenBleAndRequireAConnectedOutput() {
        val route = CallAudioRoutes(loader).scoCommunicationFallback()
        for (stock in listOf(null, Attributes(7, "sco", "headset"))) {
            val broker = Broker()
            broker.scoRequested = stock == null
            val inventory = broker.mDeviceInventory
            inventory.device = Device(0x20000004, "ble", "earbuds")
            inventory.otherOutput = Device(0x100, "a2dp", "headphones")
            val a2dp = route(broker, true, stock) as Attributes
            assertEquals(0x100, a2dp.type)
            assertEquals("a2dp", a2dp.address)
            assertEquals("headphones", a2dp.name)

            inventory.otherOutput = null
            val ble = route(broker, true, stock) as Attributes
            assertEquals(0x20000004, ble.type)
            assertEquals("ble", ble.address)
            assertEquals("earbuds", ble.name)

            inventory.device = null
            assertNull(route(broker, true, stock))
            assertEquals(if (stock == null) listOf(7, 7, 7) else emptyList<Int>(), broker.requestedTypes)
        }
    }

    @Test fun defaultRoutePrefersA2dpThenBleButDefersToEveryWiredAndUsbOutput() {
        val broker = Broker()
        val inventory = broker.mDeviceInventory
        val route = CallAudioRoutes(loader).a2dpDefault()
        assertNull(route(broker, true))
        for (type in listOf(0x20000000, 0x20000001, 0x20000004, 0x80)) {
            inventory.device = Device(type, "bt", "headphones")
            inventory.otherOutput = null
            val selected = route(broker, true) as Attributes
            assertEquals(type, selected.type)
            assertEquals("bt", selected.address)
            assertEquals("headphones", selected.name)
            inventory.otherOutput = Device(0x100, "a2dp", "headphones")
            if (type != 0x80) assertEquals(0x100, (route(broker, true) as Attributes).type)
            for (wired in listOf(0x4, 0x8, 0x2000, 0x4000, 0x4000000)) {
                inventory.otherOutput = Device(wired, "", "")
                assertNull(route(broker, true))
            }
        }
    }

    @Test fun scoBlockerChecksAttributionEvenDuringAppCallsAndNormalRecording() {
        val broker = Broker()
        val helper = Helper(broker)
        val block = CallAudioRoutes(loader).scoBlocker()
        for (mode in listOf(0, 3)) {
            broker.mAudioModeOwner.mMode = mode
            for (source in listOf(null, Any(), Attribution(-1), Attribution(1000), Attribution(1001), Attribution(1002))) {
                assertFalse(block(helper, true, true, source))
            }
            assertTrue(block(helper, true, true, Attribution()))
        }
        broker.mAudioModeOwner.mUid = 1000
        assertFalse(block(helper, true, true, Attribution()))
    }

    @Test fun noScoRequestOrAnExplicitOutputKeepsTheStockRoute() {
        val broker = Broker()
        broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
        val route = CallAudioRoutes(loader).scoCommunicationFallback()
        assertNull(route(broker, true, null))
        broker.scoRequested = true
        for (type in listOf(1, 2, 3, 8, 11, 12, 22, 26)) {
            assertNull(route(broker, true, Attributes(type, "", "")))
        }
        assertEquals(listOf(7), broker.requestedTypes)
    }

    @Test fun allRoutesRespectModeAndSystemOwnershipIncludingSco() {
        val broker = Broker()
        val helper = Helper(broker)
        val routes = CallAudioRoutes(loader)
        val block = routes.scoBlocker()
        val output = routes.a2dpDefault()
        val redirect = routes.scoCommunicationFallback()
        val forceMic = routes.builtinMicPolicy()
        broker.mDeviceInventory.device = Device(0x100, "address", "headphones")
        broker.scoRequested = true
        for (mode in 0..6) for (uid in listOf(1000, 10123)) for (enabled in listOf(true, false)) {
            broker.mAudioModeOwner.mMode = mode
            broker.mAudioModeOwner.mUid = uid
            val expected = enabled && mode == 3 && uid != 1000
            assertEquals(expected, block(helper, enabled, false, Attribution()))
            assertEquals(expected, redirect(broker, enabled, null) != null)
            assertEquals(expected, redirect(broker, enabled, Attributes(7, "", "")) != null)
            assertEquals(if (expected) BuiltinMicScope.VOIP_ONLY else BuiltinMicScope.NONE,
                forceMic(broker, enabled, false))
            val device = output(broker, enabled) as Attributes?
            if (expected) {
                assertEquals(0x100, requireNotNull(device).type)
                assertEquals("address", device.address)
                assertEquals("headphones", device.name)
            } else assertNull(device)
        }
    }

    @Test fun ringingCarrierCallsAndSystemOwnershipReleaseAnActiveMicPreference() {
        val broker = Broker()
        broker.mDeviceInventory.device = Device(0x80, "address", "headphones")
        val forceMic = CallAudioRoutes(loader).builtinMicPolicy()
        val mic = BuiltinMicPreference(loader)
        for ((mode, uid) in listOf(1 to 10123, 2 to 10123, 3 to 1000)) {
            broker.mAudioModeOwner.mMode = 3
            broker.mAudioModeOwner.mUid = 10123
            assertTrue(mic.update { forceMic(broker, true, false) })
            broker.mAudioModeOwner.mMode = mode
            broker.mAudioModeOwner.mUid = uid
            mic.update { forceMic(broker, true, false) }
            mic.update { forceMic(broker, true, false) }
        }
        assertEquals(listOf(true, false, true, false, true, false), AudioSystem.changes)
    }

    @Test fun systemCallModesClearAllRecordingPresetsEvenWithBluetoothMicDisabled() {
        val broker = Broker()
        broker.mDeviceInventory.device = Device(0x20000000, "", "")
        val scope = CallAudioRoutes(loader).builtinMicPolicy()
        val mic = BuiltinMicPreference(loader)
        val presets = CallAudioPolicy.ALL_CAPTURE_PRESETS
        for ((mode, uid) in listOf(1 to 10123, 2 to 10123, 3 to 1000, 4 to 10123, 5 to 10123, 6 to 10123)) {
            broker.mAudioModeOwner.mMode = 0
            assertTrue(mic.update { scope(broker, true, true) })
            broker.mAudioModeOwner.mMode = mode
            broker.mAudioModeOwner.mUid = uid
            mic.update { scope(broker, true, true) }
            assertEquals(presets.map { it to true } + presets.map { it to false }, AudioSystem.operations)
            AudioSystem.operations.clear()
        }
    }

    @Test fun restoreDevicesReappliesUnchangedPresetsAndForgetsLostServerState() {
        val mic = BuiltinMicPreference(loader)
        val presets = CallAudioPolicy.ALL_CAPTURE_PRESETS
        assertTrue(mic.update { BuiltinMicScope.ALL_RECORDING })
        assertFalse(mic.update { BuiltinMicScope.ALL_RECORDING })
        AudioSystem.failingPreset = 7
        assertTrue(mic.update(forceReapply = true) { BuiltinMicScope.ALL_RECORDING })
        assertEquals((presets + presets).map { it to true }, AudioSystem.operations)
        assertEquals("1,5,6,9,10", mic.presetSummary)
        AudioSystem.operations.clear()
        AudioSystem.failingPreset = null
        assertTrue(mic.update { BuiltinMicScope.ALL_RECORDING })
        assertFalse(mic.update(forceReapply = true) { BuiltinMicScope.NONE })
        assertEquals("-", mic.presetSummary)
        assertEquals(listOf(7 to true), AudioSystem.operations)
    }

    @Test fun micChangesOnlyOnSuccessfulTransitionsAndClearsOnUnknownState() {
        val broker = Broker()
        val routes = CallAudioRoutes(loader)
        val output = routes.a2dpDefault()
        val forceMic = routes.builtinMicPolicy()
        val mic = BuiltinMicPreference(loader)
        fun update() = mic.update { forceMic(broker, true, false) }
        assertFalse(update())
        broker.mDeviceInventory.device = Device(0x20000000, "address", "headset")
        assertEquals(0x20000000, (output(broker, true) as Attributes).type)
        assertTrue(update())
        assertFalse(update())
        broker.mPreferredCommunicationDevice = Attributes(2, "", "speaker")
        assertFalse(update())
        assertFalse(update())
        assertEquals(listOf(true, false), AudioSystem.changes)
        broker.mPreferredCommunicationDevice = null
        broker.mDeviceInventory.device = Device(0x20000004, "address", "headset")
        assertEquals(0x20000004, (output(broker, true) as Attributes).type)
        assertTrue(update())
        mic.update { error("経路を取得できません") }
        assertEquals(listOf(true, false, true, false), AudioSystem.changes)
        AudioSystem.result = -1
        assertFalse(update())
        AudioSystem.result = 0
        assertTrue(update())
        AudioSystem.result = -1
        mic.update { BuiltinMicScope.NONE }
        AudioSystem.result = 0
        mic.update { BuiltinMicScope.NONE }
        mic.update { BuiltinMicScope.NONE }
        assertEquals(listOf(true, false, true, false, true, true, false, false), AudioSystem.changes)
        assertTrue(AudioSystem.operations.all { it.first == 7 })
    }

    @Test fun normalRecordingRespectsWiredAndUsbInputsEvenWithBluetoothOutput() {
        val broker = Broker()
        val routes = CallAudioRoutes(loader)
        val scope = routes.builtinMicPolicy()
        broker.mAudioModeOwner.mMode = 0
        broker.mAudioModeOwner.mUid = 1000
        assertTrue(routes.scoBlocker()(Helper(broker), false, true, Attribution()))
        assertEquals(BuiltinMicScope.NONE, scope(broker, false, true))
        for (bt in listOf(0x80, 0x20000000, 0x20000001, 0x20000004)) {
            broker.mDeviceInventory.device = Device(bt, "", "")
            assertEquals(BuiltinMicScope.ALL_RECORDING, scope(broker, false, true))
            for (type in listOf(0x10, 0x800, 0x1000, 0x2000000)) {
                broker.mDeviceInventory.input = Device(Int.MIN_VALUE or type, "", "")
                assertEquals(BuiltinMicScope.NONE, scope(broker, true, true))
            }
            broker.mDeviceInventory.input = null
        }
    }

    @Test fun transitionsOnlyChangeTheDifferenceAndRetryFailedPresetsIndependently() {
        val mic = BuiltinMicPreference(loader)
        val extra = listOf(1, 5, 6, 9, 10)
        assertTrue(mic.update { BuiltinMicScope.VOIP_ONLY })
        AudioSystem.failingPreset = 5
        assertTrue(mic.update { BuiltinMicScope.ALL_RECORDING })
        assertEquals("1,6,7,9,10", mic.presetSummary)
        AudioSystem.failingPreset = null
        assertTrue(mic.update { BuiltinMicScope.ALL_RECORDING })
        assertFalse(mic.update { BuiltinMicScope.ALL_RECORDING })
        assertEquals(listOf(7 to true) + extra.map { it to true } + (5 to true), AudioSystem.operations)
        AudioSystem.operations.clear()
        AudioSystem.failingPreset = 1
        mic.update { BuiltinMicScope.VOIP_ONLY }
        assertEquals("1,7", mic.presetSummary)
        AudioSystem.failingPreset = null
        mic.update { BuiltinMicScope.NONE }
        mic.update { BuiltinMicScope.NONE }
        assertEquals((extra + listOf(1, 7)).map { it to false }, AudioSystem.operations)
        assertEquals("-", mic.presetSummary)
    }
}
