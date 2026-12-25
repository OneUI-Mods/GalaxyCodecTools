package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothDevice
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadsetPolicyTest {
    @Test fun onlyAvailableCoreHooksDetermineHeadsetStatus() {
        assertEquals("installed", headsetHookStatus(6, hasVirtualCall = false))
        assertEquals("installed", headsetHookStatus(7, hasVirtualCall = true))
        assertEquals("partial", headsetHookStatus(6, hasVirtualCall = true))
        assertEquals("partial", headsetHookStatus(5, hasVirtualCall = false))
        assertEquals("unmatched", headsetHookStatus(0, hasVirtualCall = false))
    }

    @Test fun bluetoothMicOptOutAlsoBlocksRecognitionAndProtectsRealCalls() {
        for (keep in listOf(false, true)) for (disableMic in listOf(false, true)) {
            val settings = CodecSettings(keepHighQualityInVoip = keep, disableBluetoothMic = disableMic)
            assertEquals(keep || disableMic, HeadsetPolicy.shouldBlockVirtualVoiceCall(
                settings.keepHighQualityInVoipActive, settings.disableBluetoothMicActive, false))
            assertFalse(HeadsetPolicy.shouldBlockVirtualVoiceCall(keep, disableMic, true))
            assertEquals(disableMic, HeadsetPolicy.shouldBlockVoiceRecognition(settings.disableBluetoothMicActive))
            assertFalse(HeadsetPolicy.shouldBlockVoiceRecognition(
                settings.copy(masterEnabled = false).disableBluetoothMicActive))
        }
        val summary = HeadsetPolicy.formatStateSummary("installed", false, false, null, 0,
            btMicOff = true, voiceBlocked = 4)
        assertTrue(";btMicOff=true;voiceBlocked=4" in summary)
        assertTrue(";voipKeepHq=false;voipBlocked=0" in summary)
    }

    @Test fun onlyVirtualCallsWithoutAnActiveOrRingingCallAreBlocked() {
        assertTrue(HeadsetPolicy.shouldBlockVirtualVoiceCall(true, false))
        assertFalse(HeadsetPolicy.shouldBlockVirtualVoiceCall(true, true))
        assertFalse(HeadsetPolicy.shouldBlockVirtualVoiceCall(false, false))
        assertFalse(HeadsetPolicy.shouldBlockVirtualVoiceCall(false, true))
        assertTrue(HeadsetPolicy.formatStateSummary("installed", false, false, null, 0, true, 7)
            .endsWith(";voipKeepHq=true;voipBlocked=7"))
    }

    private class CallState(private val active: Boolean, private val ringing: Boolean?) {
        var virtual = true
        var stops = 0
        fun isInCall() = active
        fun isRinging() = ringing ?: error("着信状態を取得できません")
        fun isVirtualCallStarted() = virtual
        fun stopScoUsingVirtualVoiceCall() {
            stops++
            virtual = false
        }
    }

    private class DelegatingService(val mSystemInterface: CallState)

    private class Device
    private class PendingRecognition(val mVoiceRecognitionDevice: Device)
    private class RecognitionService(val mSystemInterface: CallState) {
        var mVoiceRecognitionStarted = false
        var mVoiceRecognitionTimeoutEvent: PendingRecognition? = null
        val mActiveDevice = Device()
        val stopped = mutableListOf<Device>()

        fun stopVoiceRecognition(device: Device) {
            check(device === mActiveDevice)
            stopped.add(device)
            mVoiceRecognitionStarted = false
        }

        fun stopVoiceRecognitionByHeadset(device: Device) {
            check(device === mVoiceRecognitionTimeoutEvent?.mVoiceRecognitionDevice)
            stopped.add(device)
            mVoiceRecognitionTimeoutEvent = null
        }
    }

    @Test fun enablingMicOptOutStopsOngoingAndPendingRecognitionOnlyOutsideRealCalls() {
        for (call in listOf(CallState(true, false), CallState(false, true), CallState(false, null))) {
            val service = RecognitionService(call)
            service.mVoiceRecognitionStarted = true
            stopVoiceRecognitionIfNeeded(service) { true }
            assertTrue(service.stopped.isEmpty())
        }
        val service = RecognitionService(CallState(false, false))
        stopVoiceRecognitionIfNeeded(service) { true }
        service.mVoiceRecognitionStarted = true
        stopVoiceRecognitionIfNeeded(service) { false }
        assertTrue(service.stopped.isEmpty())
        stopVoiceRecognitionIfNeeded(service) { true }
        stopVoiceRecognitionIfNeeded(service) { true }
        val pending = Device()
        service.mVoiceRecognitionTimeoutEvent = PendingRecognition(pending)
        stopVoiceRecognitionIfNeeded(service) { true }
        assertEquals(listOf(service.mActiveDevice, pending), service.stopped)
    }

    @Test fun unknownCallStateAlwaysUsesStockBehavior() {
        assertFalse(isRealCallActive(CallState(false, false)))
        assertTrue(isRealCallActive(CallState(true, false)))
        assertTrue(isRealCallActive(CallState(false, true)))
        assertTrue(isRealCallActive(CallState(false, null)))
        assertFalse(isRealCallActive(DelegatingService(CallState(false, false))))
        assertTrue(isRealCallActive(DelegatingService(CallState(true, false))))
        assertTrue(isRealCallActive(DelegatingService(CallState(false, true))))
        assertTrue(isRealCallActive(DelegatingService(CallState(false, null))))
        assertTrue(isRealCallActive(Any()))
        assertTrue(isRealCallActive(null))
    }

    @Test fun enablingStopsOnlyAnExistingVirtualCallWhileStillEnabled() {
        for (service in listOf(CallState(true, false), CallState(false, true), CallState(false, null))) {
            service.virtual = false
            stopVirtualCallIfNeeded(service) { true }
            assertEquals(0, service.stops)
        }
        // 純正が仮想通話を通話数に含める機種も、停止判定には仮想通話の状態だけを使う。
        for (active in listOf(false, true)) {
            val service = CallState(active, false)
            stopVirtualCallIfNeeded(service) { false }
            assertEquals(0, service.stops)
            stopVirtualCallIfNeeded(service) { true }
            stopVirtualCallIfNeeded(service) { true }
            assertEquals(1, service.stops)
        }
    }

    @Test fun aptxVoiceResetWithoutDevicesUsesOneNullTargetOnlyWhenDisabling() {
        val device = Device()
        val active = Device()
        assertEquals(setOf<Device?>(null), aptxVoiceTargets<Device>(emptySet(), null, false))
        assertTrue(aptxVoiceTargets<Device>(emptySet(), null, true).isEmpty())
        for (enabled in listOf(true, false)) {
            assertEquals(setOf(active), aptxVoiceTargets(emptySet(), active, enabled))
            assertEquals(setOf(device), aptxVoiceTargets(setOf(device), device, enabled))
            assertEquals(setOf(device, active), aptxVoiceTargets(setOf(device), active, enabled))
        }
    }

    @Test fun onlyUnsetOrDisabledLc3IsEnabled() {
        for (value in listOf(-3, -2, -1, 0, 1, 2)) {
            assertEquals(value, HeadsetPolicy.overrideScoCodecEnabled(false, 4, value))
            assertEquals(value, HeadsetPolicy.overrideScoCodecEnabled(true, 1, value))
            assertEquals(if (value == -2 || value == 0) 1 else value,
                HeadsetPolicy.overrideScoCodecEnabled(true, 4, value))
        }
    }

    @Test fun disableGuardIsLimitedToLc3WhileActive() {
        assertTrue(HeadsetPolicy.shouldBlockScoCodecDisable(true, 4, false))
        assertFalse(HeadsetPolicy.shouldBlockScoCodecDisable(false, 4, false))
        assertFalse(HeadsetPolicy.shouldBlockScoCodecDisable(true, 4, true))
        assertFalse(HeadsetPolicy.shouldBlockScoCodecDisable(true, 0, false))
    }

    @Test fun aptxOverridePreservesLc3AndUnknownCodecs() {
        for (requested in listOf(false, true)) {
            assertEquals(requested, HeadsetPolicy.overrideAptxSwbEnable(false, 1, requested))
            assertEquals(requested, HeadsetPolicy.overrideAptxSwbEnable(true, 0, requested))
            assertEquals(requested, HeadsetPolicy.overrideAptxSwbEnable(true, 4, requested))
            assertTrue(HeadsetPolicy.overrideAptxSwbEnable(true, 1, requested))
        }
    }

    @Test fun observedCodecIsSeparateFromEnabledPolicies() {
        assertEquals("lc3_swb", HeadsetPolicy.swbEvent(0, 2))
        assertEquals("aptx_voice", HeadsetPolicy.swbEvent(1, 2))
        assertEquals("off", HeadsetPolicy.swbEvent(1, 0))
        assertEquals("off", HeadsetPolicy.swbEvent(0, 1))
        assertNull(HeadsetPolicy.swbEvent(2, 2))
        assertNull(HeadsetPolicy.swbEvent(0, -1))
        assertEquals("partial;lc3Swb=true;aptxVoice=false;activeSwb=aptx_voice;lc3Supported=2;" +
            "voipKeepHq=false;voipBlocked=0",
            HeadsetPolicy.formatStateSummary("partial", true, false, "aptx_voice", 2))
        assertTrue("activeSwb=-" in HeadsetPolicy.formatStateSummary("unmatched", false, false, null, 0))
    }

    private class Service {
        fun startVoiceRecognition() = Unit
        fun startVoiceRecognitionByHeadset() = true
        fun startScoUsingVirtualVoiceCall() = true
        fun unrelated() = Unit
        class Binder {
            fun startScoUsingVirtualVoiceCall(service: Service) = service.startScoUsingVirtualVoiceCall()
            fun startVoiceRecognition(service: Service) = service.startVoiceRecognition()
        }
    }

    private class Machine {
        fun handle() = Unit
        class Connected {
            fun processMessage() = Unit
        }
    }

    private class RecognitionOverloads {
        fun startVoiceRecognition(device: BluetoothDevice, source: String) = true
        fun startVoiceRecognition(device: BluetoothDevice) = true
        fun startVoiceRecognition(device: BluetoothDevice, reason: Int) = 1
        fun startVoiceRecognition(source: String, device: BluetoothDevice) = true
        fun startVoiceRecognition() = true
        companion object {
            @JvmStatic fun startVoiceRecognition(device: BluetoothDevice, enabled: Boolean) = true
        }
    }

    @Test fun recognitionMatchesDeviceFirstBooleanOverloadsIncludingSamsung() {
        val owner = RecognitionOverloads::class.java
        val device = BluetoothDevice::class.java
        assertEquals(listOf(owner.getDeclaredMethod("startVoiceRecognition", device),
            owner.getDeclaredMethod("startVoiceRecognition", device, String::class.java)),
            voiceRecognitionMethods(owner))
        assertTrue(voiceRecognitionMethods(null).isEmpty())
    }

    private class ServiceBinder {
        fun startVoiceRecognition() = true
        private fun dispatch() = Unit
    }

    @Test fun deoptimizesDeclaredMethodsOfSeparateHeadsetServiceBinderWhenAvailable() {
        val binder = ServiceBinder::class.java
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> =
                if (name == "com.android.bluetooth.hfp.HeadsetServiceBinder") binder else super.loadClass(name)
        }
        val callers = headsetCallers(Service::class.java, null, loader)
        assertTrue(binder.getDeclaredMethod("startVoiceRecognition") in callers)
        assertTrue(binder.getDeclaredMethod("dispatch") in callers)
        assertFalse(binder.getDeclaredConstructor() in callers)
    }

    @Test fun deoptimizesVoiceRecognitionAndNestedStateHandlersIfPresent() {
        val service = Service::class.java
        val callers = headsetCallers(service, Machine::class.java)
        assertTrue(service.getDeclaredConstructor() in callers)
        assertTrue(service.getDeclaredMethod("startVoiceRecognition") in callers)
        assertTrue(service.getDeclaredMethod("startVoiceRecognitionByHeadset") in callers)
        assertTrue(Service.Binder::class.java.getDeclaredMethod("startVoiceRecognition", service) in callers)
        assertTrue(service.getDeclaredMethod("startScoUsingVirtualVoiceCall") in callers)
        assertTrue(Service.Binder::class.java.getDeclaredMethod("startScoUsingVirtualVoiceCall", service) in callers)
        assertFalse(service.getDeclaredMethod("unrelated") in callers)
        assertTrue(Machine::class.java.getDeclaredMethod("handle") in callers)
        assertTrue(Machine.Connected::class.java.getDeclaredMethod("processMessage") in callers)
        assertTrue(headsetCallers(null, null).isEmpty())
    }

    @Test fun lc3RestoresOnlySuccessfulChangesAndPreservesOriginalsAcrossReload() {
        val overrides = Lc3Overrides<String>()
        val stock = mutableMapOf("enabled" to 1, "disabled" to 0, "unset" to -2, "other" to 2)
        val writes = mutableListOf<Pair<String, Boolean>>()
        fun write(device: String, enabled: Boolean): Boolean {
            writes.add(device to enabled)
            stock[device] = if (enabled) 1 else 0
            return true
        }
        assertTrue(overrides.sync(true, listOf("enabled", "disabled", "unset"), stock::get, ::write))
        assertEquals(listOf("disabled" to true), writes)
        assertFalse(overrides.sync(true, listOf("missing", "other"), stock::get, ::write))
        assertTrue(overrides.sync(true, listOf("disabled"), { error("上書き後に再取得") }, ::write))
        assertEquals(mapOf("disabled" to 0), overrides.snapshot())
        val next = Lc3Overrides(overrides.snapshot())
        assertTrue(next.sync(false, emptyList(), stock::get, ::write))
        assertEquals("disabled" to false, writes.last())
        assertEquals(3, writes.size)
        assertFalse(next.hasChanges())
        assertEquals(mapOf("enabled" to 1, "disabled" to 0, "unset" to -2, "other" to 2), stock)
    }

    @Test fun lc3PartialFailureRetainsOnlyOutstandingDevicesForRetry() {
        val overrides = Lc3Overrides<Int>()
        val devices = listOf(1, 2, 3)
        assertFalse(overrides.sync(true, devices, { 0 }) { device, _ -> device != 2 })
        assertEquals(mapOf(1 to 0, 3 to 0), overrides.snapshot())
        assertFalse(overrides.sync(false, devices, { null }) { device, _ -> device != 3 })
        assertEquals(mapOf(3 to 0), overrides.snapshot())
        assertTrue(overrides.sync(false, emptyList(), { null }) { device, enabled -> device == 3 && !enabled })
        assertFalse(overrides.hasChanges())
    }
}
