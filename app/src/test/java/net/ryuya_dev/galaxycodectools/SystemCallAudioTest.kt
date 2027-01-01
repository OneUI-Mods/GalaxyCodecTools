package net.ryuya_dev.galaxycodectools

import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class SystemCallAudioTest {
    private class Token
    private class Attribution(val uid: Int = 10123)
    private class ModeOwner(var mMode: Int = 3, var mUid: Int = 10123)
    private class SetModeDeathHandler(val mUid: Int, val mMode: Int = 3)
    private class AudioService {
        var mSetModeDeathHandlers: List<SetModeDeathHandler> = emptyList()
    }

    private object TestBinder {
        var cleared = false
        var restores = 0
        @JvmStatic fun clearCallingIdentity(): Long {
            check(!cleared)
            cleared = true
            return 123L
        }
        @JvmStatic fun restoreCallingIdentity(token: Long) {
            check(cleared && token == 123L)
            cleared = false
            restores++
        }
    }

    private class TelecomManager {
        var managed = false
        var inCall = false
        var failManagedCheck = false
        var failCallCheck = false
        var callChecks = 0
        fun isInManagedCall(): Boolean {
            check(TestBinder.cleared && !failManagedCheck)
            return managed
        }
        fun isInCall(): Boolean {
            callChecks++
            check(TestBinder.cleared && !failCallCheck)
            return inCall
        }
    }

    private class TestContext {
        var telecom: TelecomManager? = TelecomManager()
        var failLookup = false
        var lookups = 0
        fun getSystemService(type: Class<*>): TelecomManager? {
            lookups++
            check(TestBinder.cleared && type == TelecomManager::class.java && !failLookup)
            return telecom
        }
    }

    private class Device(val mDeviceType: Int, val mDeviceAddress: String, val mDeviceName: String)
    private class DeviceInfo(val type: Int, val address: String = "")
    private class Attributes(val type: Int, val address: String, val name: String) {
        constructor(role: Int, type: Int, address: String) : this(type, address, "") {
            check(role == ROLE_INPUT)
        }
        companion object { const val ROLE_INPUT = 1 }
    }

    @JvmRecord
    private data class CommunicationDeviceInfo(
        val mCb: Token?, val mAttributionSource: Attribution, val mDevice: Attributes?, val mOn: Boolean,
        val mScoAudioMode: Int, val mEventSource: String, val mIsPrivileged: Boolean,
    )

    private data class LegacyCommunicationDeviceInfo(
        val mCb: Token, val mUid: Int, val mDevice: Attributes, val mOn: Boolean,
        val mScoAudioMode: Int, val mEventSource: String, val mIsPrivileged: Boolean,
    )

    private class AmbiguousCommunicationDeviceInfo(val mDevice: Attributes, val other: Attributes)

    private data class VendorCommunicationDeviceInfo(val source: String?, val output: Attributes, val token: Token)
    private class OverloadedCommunicationDeviceInfo(val mCb: Token, val mDevice: Attributes) {
        constructor(device: Attributes, cb: Token) : this(cb, device)
    }

    private class Inventory {
        val mConnectedDevices = linkedMapOf<String, Device>()
        val mDevicesLock = Any()
        var device: Device? = null
        var otherOutput: Device? = null
        var input: Device? = null
        fun getFirstConnectedDeviceOfTypes(types: Set<Int>) = device?.takeIf { it.mDeviceType in types }
            ?: otherOutput?.takeIf { it.mDeviceType in types }
            ?: input?.takeIf { it.mDeviceType in types }
    }

    private class Broker {
        val mAudioModeOwner = ModeOwner()
        val mAudioService = AudioService()
        val mContext = TestContext()
        val mDeviceInventory = Inventory()
        var mPreferredCommunicationDevice: Attributes? = null
        var mActiveCommunicationDevice: DeviceInfo? = null
        var scoRequested = false
        val requestedTypes = mutableListOf<Int>()
        private fun isDeviceRequestedForCommunication(type: Int): Boolean {
            requestedTypes.add(type)
            return type == 7 && scoRequested
        }
        private fun preferredCommunicationDevice(): Attributes? = mPreferredCommunicationDevice
        fun preferredCommunicationDevice(type: Int): Attributes? = null
        private fun getDefaultCommunicationDevice(): Attributes? = null
        private fun setCommunicationRouteForClient(cb: Token, caller: Attribution, device: Attributes?,
            mode: Int, source: String, privileged: Boolean) = Unit
        private fun onSetCommunicationDeviceForClient(info: CommunicationDeviceInfo) = Unit
        private fun getCommunicationDeviceInt(): DeviceInfo? = null
        fun getCommunicationDeviceInt(uid: Int): DeviceInfo? = null
        private fun updateCommunicationRoute(source: String) = Unit
        fun updateCommunicationRoute(source: Int) = true

        companion object {
            var available: List<DeviceInfo> = emptyList()
            @JvmStatic fun getAvailableCommunicationDevices(): List<DeviceInfo> = available
        }
    }

    private class LegacyBroker {
        val mAudioModeOwner = ModeOwner()
        val mDeviceInventory = Inventory()
        private fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Attributes?, mode: Int,
            source: String) = Unit
        private fun onSetCommunicationDeviceForClient(info: LegacyCommunicationDeviceInfo) = Unit
        private fun getCommunicationDeviceInt(): DeviceInfo? = null
    }

    private class ClientOnlyBroker {
        fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Attributes?, mode: Int) = Unit
    }

    private class AmbiguousBroker {
        fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Attributes?, mode: Int) = Unit
        fun setCommunicationRouteForClient(cb: Token, caller: Attribution, device: Attributes?, mode: Int) = Unit
        fun onSetCommunicationDeviceForClient(info: CommunicationDeviceInfo) = Unit
        fun onSetCommunicationDeviceForClient(info: LegacyCommunicationDeviceInfo) = Unit
        companion object {
            @JvmStatic fun getCommunicationDeviceInt(): DeviceInfo? = null
        }
    }

    private class IncompatibleBroker {
        fun preferredCommunicationDevice() = 7
        fun setCommunicationRouteForClient(cb: Any, uid: Int, device: Attributes?, mode: Int) = Unit
        fun setCommunicationRouteForClient(cb: Token, uid: Long, device: Attributes?, mode: Int) = Unit
        fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Any?, mode: Int) = Unit
        fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Attributes?) = Unit
        fun setCommunicationRouteForClient(cb: Token, uid: Int, device: Attributes?, mode: Int) = true
        fun onSetCommunicationDeviceForClient(info: Any) = Unit
        fun onSetCommunicationDeviceForClient(info: CommunicationDeviceInfo, mode: Int) = Unit
        fun getCommunicationDeviceInt(): Attributes? = null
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
        Broker.available = emptyList()
        TestBinder.cleared = false
        TestBinder.restores = 0
        AudioSystem.changes.clear()
        AudioSystem.operations.clear()
        AudioSystem.result = 0
        AudioSystem.failingPreset = null
    }

    private fun loaderFor(broker: Class<*>) = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.server.audio.AudioDeviceBroker" -> broker
            "com.android.server.audio.AudioDeviceBroker\$BrokerHandler" -> BrokerHandler::class.java
            "com.android.server.audio.AudioService\$SetModeDeathHandler" -> SetModeDeathHandler::class.java
            "com.android.server.audio.BtHelper" -> Helper::class.java
            "android.os.Binder" -> TestBinder::class.java
            "android.telecom.TelecomManager" -> TelecomManager::class.java
            "android.os.IBinder" -> Token::class.java
            "android.content.AttributionSource" -> Attribution::class.java
            "android.media.AudioDeviceAttributes" -> Attributes::class.java
            "android.media.AudioDeviceInfo" -> DeviceInfo::class.java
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

    @Test fun resolvesAndDeoptimizesBothGenerationsOfClientRoutingMethods() {
        fun checkBroker(broker: Class<*>, info: Class<*>, caller: Class<*>, vararg extra: Class<*>) {
            val symbols = SystemAudioSymbols(loaderFor(broker))
            val route = broker.getDeclaredMethod("setCommunicationRouteForClient", Token::class.java, caller,
                Attributes::class.java, Integer.TYPE, String::class.java, *extra)
            val request = broker.getDeclaredMethod("onSetCommunicationDeviceForClient", info)
            val reported = broker.getDeclaredMethod("getCommunicationDeviceInt")
            assertEquals(route, symbols.setCommunicationRouteForClient())
            assertEquals(request, symbols.onSetCommunicationDeviceForClient())
            assertEquals(reported, symbols.getCommunicationDeviceInt())
            assertTrue(symbols.deoptimizeTargets().containsAll(listOf(route, request, reported)))
        }
        checkBroker(Broker::class.java, CommunicationDeviceInfo::class.java, Attribution::class.java,
            java.lang.Boolean.TYPE)
        checkBroker(LegacyBroker::class.java, LegacyCommunicationDeviceInfo::class.java, Integer.TYPE)
    }

    @Test fun clientRedirectRequiresAResolvedAndSuccessfullyInstalledStopHook() {
        val missing = SystemAudioSymbols(loaderFor(ClientOnlyBroker::class.java))
        assertTrue(missing.setCommunicationRouteForClient() != null)
        assertNull(missing.clientRouteAfterStop { error("停止メソッドが存在しません") })
        val symbols = SystemAudioSymbols(loader)
        assertNull(symbols.clientRouteAfterStop { false })
        val installed = mutableListOf<String>()
        val client = symbols.clientRouteAfterStop { stop -> installed.add(stop.name) }
        installed.add(requireNotNull(client).name)
        assertEquals(listOf("onSetCommunicationDeviceForClient", "setCommunicationRouteForClient"), installed)
    }

    @Test fun skipsMissingIncompatibleAndAmbiguousClientRoutingMethods() {
        for (broker in listOf(Any::class.java, IncompatibleBroker::class.java, AmbiguousBroker::class.java)) {
            val symbols = SystemAudioSymbols(loaderFor(broker))
            assertNull(symbols.setCommunicationRouteForClient())
            assertNull(symbols.onSetCommunicationDeviceForClient())
            assertNull(symbols.getCommunicationDeviceInt())
        }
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

    @Test fun clientScoUsesConnectedA2dpBeforeBleForBothCallerFormats() {
        fun checkRoute(broker: Any, inventory: Inventory, caller: Any) {
            val redirect = CallAudioRoutes(loaderFor(broker.javaClass)).scoClientRouteRedirector()
            val sco = Attributes(7, "sco", "headset")
            inventory.device = Device(0x20000004, "ble", "earbuds")
            inventory.otherOutput = Device(0x80, "a2dp", "headphones")
            val a2dp = redirect(broker, true, caller, sco) as Attributes
            assertEquals(0x80, a2dp.type)
            assertEquals("a2dp", a2dp.address)
            assertEquals("headphones", a2dp.name)
            inventory.otherOutput = null
            val ble = redirect(broker, true, caller, sco) as Attributes
            assertEquals(0x20000004, ble.type)
            assertEquals("ble", ble.address)
            assertEquals("earbuds", ble.name)
            inventory.device = null
            assertNull(redirect(broker, true, caller, sco))
        }
        val broker = Broker()
        checkRoute(broker, broker.mDeviceInventory, Attribution())
        val legacy = LegacyBroker()
        checkRoute(legacy, legacy.mDeviceInventory, 10123)
    }

    @Test fun scoRedirectSearchesBothTransportsForTheRequestedAddressBeforeFallingBack() {
        val broker = Broker()
        val inventory = broker.mDeviceInventory
        val redirect = CallAudioRoutes(loader).scoClientRouteRedirector()
        fun selected(address: String) = redirect(broker, true, Attribution(), Attributes(7, address, "")) as Attributes
        inventory.device = Device(0x80, "first", "headphones")
        inventory.mConnectedDevices["first"] = requireNotNull(inventory.device)
        inventory.mConnectedDevices["input"] = Device(0x80000008.toInt(), "AA:BB", "mic")
        inventory.mConnectedDevices["ble"] = Device(0x20000004, "AA:BB", "earbuds")
        assertEquals("earbuds", selected("aa:bb").name)
        inventory.mConnectedDevices["a2dp"] = Device(0x100, "AA:BB", "speaker")
        assertEquals("speaker", selected("AA:BB").name)
        assertEquals("headphones", selected("unknown").name)
        assertEquals("headphones", selected("").name)
        inventory.mConnectedDevices.clear()
        assertEquals("headphones", selected("AA:BB").name)
    }

    @Test fun clientRedirectPreservesExplicitRoutesAndUnknownOrSystemCallers() {
        val broker = Broker()
        broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
        val redirect = CallAudioRoutes(loader).scoClientRouteRedirector()
        val sco = Attributes(7, "", "")
        for (caller in listOf(null, Any(), -1, 1000, 1001, 1002, Attribution(-1), Attribution(1000),
            Attribution(1001), Attribution(1002))) {
            assertNull(redirect(broker, true, caller, sco))
        }
        assertNull(redirect(broker, true, Attribution(), null))
        for (type in listOf(1, 2, 3, 8, 11, 12, 22, 26, 27, 33)) {
            assertNull(redirect(broker, true, Attribution(), Attributes(type, "", "")))
        }
    }

    @Test fun recordStopUsesOnlyTheTrackedClientsDeviceAndPreservesTheOriginal() {
        val routes = CallAudioRoutes(loader)
        val tracker = RedirectedScoTracker()
        val type = CommunicationDeviceInfo::class.java
        assertTrue(type.isRecord)
        val stop = requireNotNull(routes.scoStopRequest(type, tracker))
        val token = Token()
        val sco = Attributes(7, "sco", "headset")
        val target = Attributes(8, "a2dp", "headphones")
        val request = CommunicationDeviceInfo(token, Attribution(), sco, false, -1, "stopBluetoothSco", true)
        assertNull(stop(request))
        tracker.update(token, target)
        assertNull(stop(request.copy(mOn = true)))
        assertNull(stop(request.copy(mCb = null)))
        assertNull(stop(request.copy(mCb = Token())))
        assertNull(stop(request.copy(mDevice = null)))
        assertNull(stop(request.copy(mDevice = Attributes(2, "", ""))))
        val cloned = stop(request) as CommunicationDeviceInfo
        assertNotSame(request, cloned)
        assertEquals(request.copy(mDevice = target), cloned)
        assertSame(sco, request.mDevice)
        assertNull(tracker.target(token))
        assertNull(stop(request))
        tracker.update(token, target)
        tracker.update(token, null)
        assertNull(stop(request))
    }

    @Test fun redirectedStopsSurviveRoutingDisableMasterDisableAndHotReload() {
        val routes = CallAudioRoutes(loader)
        val token = Token()
        val target = Attributes(8, "a2dp", "headphones")
        val request = CommunicationDeviceInfo(token, Attribution(), Attributes(7, "sco", ""), false,
            -1, "stopBluetoothSco", true)
        for (master in listOf(true, false)) for (reload in listOf(true, false)) {
            val previous = RedirectedScoTracker()
            previous.update(token, target)
            val settings = SystemAudioSettings(masterEnabled = master)
            assertFalse(settings.routingEnabled)
            assertTrue(settings.shouldIntercept(SCO_STOP_ID))
            assertEquals(master, settings.shouldIntercept("system.BtHelper.startBluetoothSco"))
            val tracker = if (reload) RedirectedScoTracker(previous.reloadState()) else previous
            val stop = requireNotNull(routes.scoStopRequest(request.javaClass, tracker))
            assertNull(stop(request.copy(mOn = true)))
            assertNull(stop(request.copy(mCb = Token())))
            assertEquals(request.copy(mDevice = target), stop(request))
            assertNull(previous.target(token))
            assertNull(stop(request))
        }
    }

    @Test fun stockRouteWhileMasterIsOffClearsOnlyThatClientsRedirectBeforeScoStop() {
        val broker = Broker()
        broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
        val routes = CallAudioRoutes(loader)
        val redirect = routes.scoClientRouteRedirector()
        val tracker = RedirectedScoTracker()
        val stop = requireNotNull(routes.scoStopRequest(CommunicationDeviceInfo::class.java, tracker))
        val token = Token()
        val other = Token()
        val sco = Attributes(7, "sco", "headset")
        val request = CommunicationDeviceInfo(token, Attribution(), sco, false, -1, "stopBluetoothSco", true)
        val enabled = SystemAudioSettings(masterEnabled = true, keepHighQualityInVoip = true)
        val disabled = enabled.copy(masterEnabled = false)
        var remembered: Broker? = null
        fun route(settings: SystemAudioSettings, device: Attributes): Any? {
            if (!settings.shouldIntercept(SCO_CLIENT_ID)) return null
            val args = listOf(token, request.mAttributionSource, device)
            return updateScoClientRoute(settings, tracker, args, { remembered = broker }) {
                redirect(broker, true, request.mAttributionSource, device)
            }
        }
        assertTrue(disabled.shouldIntercept(SCO_STOP_ID))
        for (device in listOf(Attributes(2, "", ""), sco)) {
            val target = requireNotNull(route(enabled, sco))
            assertSame(target, tracker.target(token))
            tracker.update(other, target)
            remembered = null
            assertNull(route(disabled, device))
            assertSame(broker, remembered)
            assertNull(tracker.target(token))
            assertNull(stop(request))
            assertSame(target, tracker.target(other))
        }
    }

    @Test fun legacyStopTracksTheLastRedirectUntilAnExplicitRouteOrRelease() {
        val broker = LegacyBroker()
        val routes = CallAudioRoutes(loaderFor(broker.javaClass))
        val redirect = routes.scoClientRouteRedirector()
        val tracker = RedirectedScoTracker()
        val type = LegacyCommunicationDeviceInfo::class.java
        assertFalse(type.isRecord)
        val stop = requireNotNull(routes.scoStopRequest(type, tracker))
        val token = Token()
        val sco = Attributes(7, "sco", "headset")
        val request = LegacyCommunicationDeviceInfo(token, 10123, sco, false, 2, "stopBluetoothSco", true)
        fun update(device: Attributes?) = tracker.update(token, redirect(broker, true, request.mUid, device))
        for (next in listOf(Attributes(2, "", ""), Attributes(26, "ble", ""), null)) {
            broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
            update(sco)
            broker.mDeviceInventory.device = Device(0x20000000, "ble", "earbuds")
            update(sco)
            val target = tracker.target(token) as Attributes
            assertEquals("ble", target.address)
            val cloned = stop(request) as LegacyCommunicationDeviceInfo
            assertNotSame(request, cloned)
            assertEquals(request.copy(mDevice = target), cloned)
            assertSame(sco, request.mDevice)
            update(next)
            assertNull(tracker.target(token))
            assertNull(stop(request))
        }
    }

    @Test fun legacyClonerAcceptsUniqueTypesAndRejectsAmbiguousFieldsOrConstructors() {
        val routes = CallAudioRoutes(loader)
        val original = VendorCommunicationDeviceInfo(null, Attributes(7, "sco", ""), Token())
        val target = Attributes(8, "a2dp", "")
        val clone = requireNotNull(routes.communicationDeviceInfoCloner(original.javaClass))
        assertEquals(original.copy(output = target), clone(original, target))
        assertNull(routes.communicationDeviceInfoCloner(AmbiguousCommunicationDeviceInfo::class.java))
        assertNull(routes.communicationDeviceInfoCloner(OverloadedCommunicationDeviceInfo::class.java))
    }

    @Test fun activeA2dpPrefersScoOverBleAndMatchingAddressesWithinEachType() {
        val broker = Broker()
        val report = CallAudioRoutes(loader).activeA2dpCommunicationDevice()
        val earpiece = DeviceInfo(1)
        val firstSco = DeviceInfo(7, "other")
        val matchingSco = DeviceInfo(7, "active")
        val firstBle = DeviceInfo(26, "other")
        val matchingBle = DeviceInfo(26, "active")
        broker.mActiveCommunicationDevice = DeviceInfo(8, "active")
        Broker.available = listOf(earpiece, firstBle, matchingBle, firstSco, matchingSco, DeviceInfo(7, "active"))
        assertSame(matchingSco, report(broker, true, earpiece))
        Broker.available = listOf(firstBle, matchingBle, firstSco, DeviceInfo(7, "second"))
        assertSame(firstSco, report(broker, true, earpiece))
        Broker.available = listOf(firstBle, matchingBle)
        assertSame(matchingBle, report(broker, true, null))
        Broker.available = listOf(firstBle, DeviceInfo(26, "second"))
        assertSame(firstBle, report(broker, true, earpiece))
        Broker.available = listOf(earpiece, DeviceInfo(2), DeviceInfo(27, "active"), DeviceInfo(33, "active"))
        assertNull(report(broker, true, earpiece))
        broker.mActiveCommunicationDevice = DeviceInfo(8)
        for (first in listOf(firstSco, firstBle)) {
            Broker.available = listOf(first, DeviceInfo(first.type))
            assertSame(first, report(broker, true, earpiece))
        }
    }

    @Test fun communicationReportPreservesExplicitOutputsAndExistingBluetoothReports() {
        val broker = Broker()
        val report = CallAudioRoutes(loader).activeA2dpCommunicationDevice()
        Broker.available = listOf(DeviceInfo(7, "active"))
        for (type in listOf(null, 1, 2, 3, 7, 11, 12, 22, 26, 27, 33)) {
            broker.mActiveCommunicationDevice = type?.let { DeviceInfo(it, "active") }
            assertNull(report(broker, true, DeviceInfo(1)))
        }
        broker.mActiveCommunicationDevice = DeviceInfo(8, "active")
        for (type in listOf(7, 26)) assertNull(report(broker, true, DeviceInfo(type, "other")))
        Broker.available = emptyList()
        assertNull(report(broker, true, DeviceInfo(1)))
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

    @Test fun pendingModeRequestOnlyChangesScoForTheRequestingAppBeforePlayback() {
        val broker = Broker()
        val helper = Helper(broker)
        val routes = CallAudioRoutes(loader)
        val block = routes.scoBlocker()
        val redirect = routes.scoClientRouteRedirector()
        val sco = Attributes(7, "sco", "headset")
        broker.mAudioModeOwner.mMode = 0
        broker.mAudioModeOwner.mUid = 1000
        broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
        broker.mAudioService.mSetModeDeathHandlers = arrayListOf(
            SetModeDeathHandler(10124, 2), SetModeDeathHandler(1000), SetModeDeathHandler(10123))
        assertTrue(block(helper, true, false, Attribution()))
        assertTrue(block(helper, false, true, Attribution()))
        for (caller in listOf(Attribution(), 10123)) {
            assertEquals("a2dp", (redirect(broker, true, caller, sco) as Attributes).address)
            assertNull(redirect(broker, false, caller, sco))
            assertNull(redirect(broker, true, caller, Attributes(2, "", "")))
        }
        for (uid in listOf(10124, 10125, 1000, 1001, 1002)) {
            assertFalse(block(helper, true, false, Attribution(uid)))
            assertNull(redirect(broker, true, Attribution(uid), sco))
        }
        for (mode in listOf(1, 2, 4, 5, 6)) {
            broker.mAudioModeOwner.mMode = mode
            assertFalse(block(helper, true, true, Attribution()))
            assertNull(redirect(broker, true, Attribution(), sco))
        }
        broker.mAudioModeOwner.mMode = 0
        broker.mAudioService.mSetModeDeathHandlers = emptyList()
        assertFalse(block(helper, true, false, Attribution()))
        assertNull(redirect(broker, true, Attribution(), sco))
        assertEquals(0, broker.mContext.lookups)
    }

    @Test fun unreadableModeRequestsLeaveTheNormalRouteAlone() {
        val broker = Broker()
        broker.mAudioModeOwner.mMode = 0
        broker.mDeviceInventory.device = Device(0x80, "a2dp", "headphones")
        // サイズ取得後に要素が削除された状況を再現する。
        broker.mAudioService.mSetModeDeathHandlers = object : AbstractList<SetModeDeathHandler>() {
            override val size = 1
            override fun get(index: Int): SetModeDeathHandler = throw IndexOutOfBoundsException()
        }
        val routes = CallAudioRoutes(loader)
        val sco = Attributes(7, "", "")
        assertFalse(routes.scoBlocker()(Helper(broker), true, false, Attribution()))
        assertNull(routes.scoClientRouteRedirector()(broker, true, Attribution(), sco))

        val legacy = LegacyBroker()
        legacy.mAudioModeOwner.mMode = 0
        legacy.mDeviceInventory.device = broker.mDeviceInventory.device
        val legacyRoutes = CallAudioRoutes(loaderFor(legacy.javaClass))
        assertNull(legacyRoutes.scoClientRouteRedirector()(legacy, true, 10123, sco))
    }

    private fun systemOwnedBroker() = Broker().apply {
        mAudioModeOwner.mUid = 1000
        mDeviceInventory.device = Device(0x80, "address", "headphones")
        mActiveCommunicationDevice = DeviceInfo(8, "address")
        Broker.available = listOf(DeviceInfo(7, "address"))
        scoRequested = true
    }

    private fun assertTelecomRoutes(routes: CallAudioRoutes, broker: Broker, voip: Boolean) {
        val sco = Attributes(7, "address", "headset")
        val block = routes.scoBlocker()
        val fallback = routes.scoCommunicationFallback()
        val redirect = routes.scoClientRouteRedirector()
        val mic = routes.builtinMicPolicy()
        fun assertOutput(device: Any?) {
            if (voip) assertEquals(0x80, (device as Attributes).type) else assertNull(device)
        }
        assertOutput(routes.a2dpDefault()(broker, true))
        assertOutput(fallback(broker, true, sco))
        assertOutput(fallback(broker, true, null))
        for (caller in listOf(Attribution(1000), Attribution())) {
            assertOutput(redirect(broker, true, caller, sco))
            assertEquals(voip, block(Helper(broker), true, false, caller))
        }
        for (uid in listOf(1001, 1002)) {
            assertNull(redirect(broker, true, uid, sco))
            assertFalse(block(Helper(broker), true, true, Attribution(uid)))
        }
        assertSame(if (voip) Broker.available.single() else null,
            routes.activeA2dpCommunicationDevice()(broker, true, DeviceInfo(1)))
        assertEquals(if (voip) BuiltinMicScope.VOIP_ONLY else BuiltinMicScope.NONE, mic(broker, true, false))
        assertEquals(if (voip) BuiltinMicScope.ALL_RECORDING else BuiltinMicScope.NONE, mic(broker, false, true))
        assertFalse(TestBinder.cleared)
        assertEquals(broker.mContext.lookups, TestBinder.restores)
    }

    @Test fun telecomVoipAcceptsSelfManagedCallsAndIndependentAppModeRequests() {
        val broker = systemOwnedBroker()
        val routes = CallAudioRoutes(loader)
        val manager = requireNotNull(broker.mContext.telecom)
        manager.inCall = true
        assertTelecomRoutes(routes, broker, voip = true)
        manager.inCall = false
        broker.mAudioService.mSetModeDeathHandlers = listOf(SetModeDeathHandler(1000), SetModeDeathHandler(10123))
        assertTelecomRoutes(routes, broker, voip = true)
        broker.mAudioService.mSetModeDeathHandlers = listOf(SetModeDeathHandler(1000), SetModeDeathHandler(1001),
            SetModeDeathHandler(1002), SetModeDeathHandler(10123, 2))
        assertTelecomRoutes(routes, broker, voip = false)
        broker.mAudioService.mSetModeDeathHandlers = emptyList()
        assertTelecomRoutes(routes, broker, voip = false)
    }

    @Test fun micPreferenceSurvivesTelecomTakingOwnershipUntilAManagedCallStarts() {
        val broker = systemOwnedBroker()
        val manager = requireNotNull(broker.mContext.telecom)
        val scope = CallAudioRoutes(loader).builtinMicPolicy()
        val mic = BuiltinMicPreference(loader)
        fun update() = mic.update { scope(broker, true, false) }

        broker.mAudioModeOwner.mUid = 10123
        broker.mAudioService.mSetModeDeathHandlers = listOf(SetModeDeathHandler(10123))
        assertTrue(update())
        manager.inCall = true
        broker.mAudioModeOwner.mUid = 1000
        assertFalse(update())
        assertEquals(listOf(7 to true), AudioSystem.operations)
        manager.managed = true
        assertFalse(update())
        assertEquals(listOf(7 to true, 7 to false), AudioSystem.operations)
    }

    @Test fun managedCallsAndTelecomFailuresOverrideEvenAnExistingAppModeRequest() {
        val broker = systemOwnedBroker()
        val routes = CallAudioRoutes(loader)
        val context = broker.mContext
        val manager = requireNotNull(context.telecom)
        broker.mAudioService.mSetModeDeathHandlers = listOf(SetModeDeathHandler(10123))
        manager.inCall = true
        manager.managed = true
        assertTelecomRoutes(routes, broker, voip = false)
        assertEquals(0, manager.callChecks)
        manager.managed = false
        manager.failManagedCheck = true
        assertTelecomRoutes(routes, broker, voip = false)
        assertEquals(0, manager.callChecks)
        manager.failManagedCheck = false
        manager.failCallCheck = true
        assertTelecomRoutes(routes, broker, voip = false)
        assertTrue(manager.callChecks > 0)
        manager.failCallCheck = false
        context.failLookup = true
        assertTelecomRoutes(routes, broker, voip = false)
        context.failLookup = false
        context.telecom = null
        assertTelecomRoutes(routes, broker, voip = false)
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
        val clientRoute = routes.scoClientRouteRedirector()
        val report = routes.activeA2dpCommunicationDevice()
        val forceMic = routes.builtinMicPolicy()
        broker.mDeviceInventory.device = Device(0x100, "address", "headphones")
        broker.mActiveCommunicationDevice = DeviceInfo(8, "address")
        Broker.available = listOf(DeviceInfo(7, "address"))
        broker.scoRequested = true
        for (mode in 0..6) for (uid in listOf(1000, 10123)) for (enabled in listOf(true, false)) {
            val previousLookups = broker.mContext.lookups
            broker.mAudioModeOwner.mMode = mode
            broker.mAudioModeOwner.mUid = uid
            val expected = enabled && mode == 3 && uid != 1000
            assertEquals(expected, block(helper, enabled, false, Attribution()))
            assertEquals(expected, redirect(broker, enabled, null) != null)
            assertEquals(expected, redirect(broker, enabled, Attributes(7, "", "")) != null)
            assertEquals(expected, clientRoute(broker, enabled, Attribution(), Attributes(7, "", "")) != null)
            assertEquals(expected, report(broker, enabled, DeviceInfo(1)) != null)
            assertEquals(if (expected) BuiltinMicScope.VOIP_ONLY else BuiltinMicScope.NONE,
                forceMic(broker, enabled, false))
            val device = output(broker, enabled) as Attributes?
            if (expected) {
                assertEquals(0x100, requireNotNull(device).type)
                assertEquals("address", device.address)
                assertEquals("headphones", device.name)
            } else assertNull(device)
            assertEquals(enabled && mode == 3 && uid == 1000, broker.mContext.lookups > previousLookups)
        }
        assertEquals(broker.mContext.lookups, TestBinder.restores)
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
