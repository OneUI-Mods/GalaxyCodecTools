package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.os.Handler
import android.os.Looper
import android.os.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable

class A2dpSymbolsTest {
    private class LegacyService {
        fun isCurrentPeerCodec(device: BluetoothDevice, type: Int) = false
    }

    @Test fun legacyPeerCheckUsesTwoArgumentsOnlyWhenTheThirdIsAbsent() {
        val resolver = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = if (name == A2dpTarget.STATUS.className)
                LegacyService::class.java else super.loadClass(name)
        })
        assertEquals(LegacyService::class.java.getDeclaredMethod("isCurrentPeerCodec",
            BluetoothDevice::class.java, Integer.TYPE), resolver.currentPeerCodec())
    }

    @Test fun peerRequestsAreScopedToTheServiceDeviceAndCallingThread() {
        val request = PeerCodecRequest<String>()
        val service = Any()
        val device = Any()
        fun current() = request.get(service, device)
        assertEquals(null, current())
        val failure = runCatching {
            request.during(service, device, "outer") {
                assertEquals("outer", current())
                assertEquals(null, request.get(Any(), device))
                assertEquals(null, request.get(service, Any()))
                val other = java.util.concurrent.FutureTask { current() }
                Thread(other).start()
                assertEquals(null, other.get())
                assertEquals("inner", request.during(service, device, "inner") { current() })
                assertEquals(null, request.during(service, device, null) { current() })
                assertEquals("outer", current())
                error("純正処理の失敗")
            }
        }.exceptionOrNull()
        assertEquals("純正処理の失敗", failure?.message)
        assertEquals(null, current())
    }

    private class NativeInterface {
        var mode = 1
        fun setOffloadMode(value: Int): Boolean {
            mode = value
            return true
        }
        fun setCodecConfigPreference(device: BluetoothDevice, config: BluetoothCodecConfig) = Unit
        fun setCodecConfigPreference(device: BluetoothDevice, configs: Array<BluetoothCodecConfig>) = true
    }

    @Test fun nativePreferencePrefersArrayAndAllowsServiceFallback() {
        val method = NativeInterface::class.java.getDeclaredMethod("setCodecConfigPreference",
            BluetoothDevice::class.java, Array<BluetoothCodecConfig>::class.java)
        assertEquals(method, symbols.nativeCodecPreference())
        assertEquals(null, A2dpSymbols(javaClass.classLoader!!).nativeCodecPreference())
    }

    private interface Source<T> {
        fun getSupportedCodecTypes(): T
    }

    private abstract class Service() : Source<List<String>> {
        constructor(enabled: Boolean) : this() { if (enabled) start() }
        fun setActiveDevice(device: BluetoothDevice) = true
        private fun setActiveDevice(device: BluetoothDevice, force: Boolean) = force
        fun updateLowLatencyAudioSupport(device: BluetoothDevice) = Unit
        private fun updateOptionalCodecsSupport(device: BluetoothDevice) = Unit
        fun enableOptionalCodecs(device: BluetoothDevice) = Unit
        fun connectionStateChanged(device: BluetoothDevice, state: Int) = Unit
        fun isCurrentPeerCodec(device: BluetoothDevice, type: Int, config: BluetoothCodecConfig?) = config != null
        fun isCurrentPeerCodec(device: BluetoothDevice, type: Int) = false
        fun getSupportCodec(device: BluetoothDevice, type: Int) = type
        fun isPeerSupportedCodec(device: BluetoothDevice, type: Int) = type == device.hashCode()
        fun setCodecConfigPreference(device: BluetoothDevice, config: BluetoothCodecConfig) = Unit
        fun start() = true
        abstract fun start(reason: Int)
        override fun getSupportedCodecTypes() = emptyList<String>()
        fun getSupportedCodecTypes(index: Int) = listOf(index)

        companion object {
            @JvmStatic fun start(reason: String) = reason
        }
    }

    private class StateMachine {
        private fun processCodecConfigEvent(event: String) = Unit
        private fun processCodecConfigEvent(status: BluetoothCodecStatus, codec: Int, flags: Int) = Unit
        class Connected {
            fun enter() = Unit
            fun processMessage(message: Message) = true
        }
        class Connecting {
            fun processMessage(message: Message) = false
        }
    }

    @Test fun resolvesOffloadHooksAndDeoptimizesAllCallers() {
        val device = BluetoothDevice::class.java
        val status = BluetoothCodecStatus::class.java
        val service = Service::class.java
        assertEquals(SourceHelper::class.java.getDeclaredMethod("notifyHalSwitchInAdvance",
            device, java.lang.Boolean.TYPE, status), symbols.notifyHalSwitchInAdvance())
        assertEquals(setOf(service.getDeclaredMethod("setActiveDevice", device),
            service.getDeclaredMethod("setActiveDevice", device, java.lang.Boolean.TYPE)),
            symbols.notifyHalSwitchInAdvanceCallers().toSet())
        assertEquals(StateMachine::class.java.getDeclaredMethod("processCodecConfigEvent",
            status, Integer.TYPE, Integer.TYPE), symbols.stateMachineCodecConfigEvent())
        assertEquals(setOf(StateMachine.Connected::class.java.getDeclaredMethod("processMessage", Message::class.java),
            StateMachine.Connecting::class.java.getDeclaredMethod("processMessage", Message::class.java)),
            symbols.stateMachineCodecConfigEventCallers().toSet())
    }

    private class VoidNative {
        var mode = 1
        private fun setOffloadMode(value: Int) { mode = value }
    }

    private class Helper(val mA2dpNativeInterface: NativeInterface? = null, val mService: Any? = null) {
        var mCurCodecId = 0
    }

    @Test fun advanceSyncOnlySkipsSoftwareWhenBothSidesAlreadyAgree() {
        val settings = CodecSettings(offloadLdac = false)
        for (requested in listOf(false, true)) {
            assertEquals(0, resolveAdvanceNativeOffloadSync(settings, 4, requested, null, -1))
            assertEquals(0, resolveAdvanceNativeOffloadSync(settings, 4, requested, false, -1))
            assertEquals(0, resolveAdvanceNativeOffloadSync(settings, 4, requested, true, 0))
            assertEquals(0, resolveAdvanceNativeOffloadSync(settings, 4, requested, false, 1))
            assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 4, requested, false, 0))
        }
    }

    @Test fun advanceSyncRestoresOffloadWithoutOverridingDualPlay() {
        val settings = CodecSettings(offloadAac = true)
        assertEquals(1, resolveAdvanceNativeOffloadSync(settings, 1, true, false, 0))
        assertEquals(1, resolveAdvanceNativeOffloadSync(settings, 1, true, false, -1))
        assertEquals(1, resolveAdvanceNativeOffloadSync(settings, 1, true, false, 1))
        assertEquals(1, resolveAdvanceNativeOffloadSync(settings, 1, true, true, 0))
        assertEquals(1, resolveAdvanceNativeOffloadSync(settings, 2, true, null, 0))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 1, true, null, -1))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 1, true, true, 1))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 1, true, true, -1))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 1, false, false, 0))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings, 1, false, true, 1))
        assertEquals(null, resolveAdvanceNativeOffloadSync(settings.copy(masterEnabled = false), 1, true, false, 0))
    }

    @Test fun nativeModeUsesHelperFirstAndSupportsVoidAndBoolean() {
        val primary = NativeInterface()
        val fallback = NativeInterface()
        val method = symbols.nativeSetOffloadMode()
        assertEquals(true, syncNativeSoftwareMode(Helper(primary), fallback, method))
        assertEquals(0, primary.mode)
        assertEquals(1, fallback.mode)
        assertEquals(true, syncNativeSoftwareMode(Helper(), fallback, method))
        assertEquals(0, fallback.mode)
        assertEquals(true, syncNativeOffloadMode(Helper(primary), fallback, method, 1))
        assertEquals(1, primary.mode)
        assertEquals(0, fallback.mode)
        assertEquals(null, syncNativeSoftwareMode(Helper(), null, method))
        assertEquals(null, syncNativeSoftwareMode(Helper(primary), null, null))
        val other = VoidNative()
        val voidSymbols = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                "com.android.bluetooth.a2dp.A2dpNativeInterface" -> VoidNative::class.java
                else -> super.loadClass(name)
            }
        })
        assertEquals(true, syncNativeSoftwareMode(null, other, voidSymbols.nativeSetOffloadMode()))
        assertEquals(0, other.mode)
    }

    private class CachedState(val mService: Any? = null) {
        var mCurCodecId = 0
        var mOffloadMode = 1
    }

    private class StateMachineWithA2dpService(val mA2dpService: Any?) {
        var mCurCodecId = 0
        var mOffloadMode = 1
    }

    @Test fun stateMachineUsesItsA2dpServiceBeforeTheFallbackForDualPlay() {
        val settings = CodecSettings(offloadAac = true)
        val dual = object { fun isDualPlayEnabled() = true }
        val single = object { fun isDualPlayEnabled() = false }
        val active = StateMachineWithA2dpService(dual)
        active.correctCodecState(settings, 1, stateMachine = true, serviceFallback = single)
        assertEquals(0, active.mCurCodecId)
        val missing = StateMachineWithA2dpService(null)
        missing.correctCodecState(settings, 1, stateMachine = true, serviceFallback = dual)
        assertEquals(0, missing.mCurCodecId)
        val inactive = StateMachineWithA2dpService(single)
        inactive.correctCodecState(settings, 1, stateMachine = true, serviceFallback = dual)
        assertEquals(CodecPolicy.CODEC_AAC, inactive.mCurCodecId)
    }

    @Test fun preservesStockIdsForLc3DisabledExtensionsAndDualPlay() {
        val stock = CodecSettings(lhdcv5Supported = false, unlockAptxAdaptive = false,
            unlockAptxLl = false, unlockLhdcv5Beta = false)
        val unlocked = stock.copy(unlockAptxAdaptive = true, unlockAptxLl = true, unlockLhdcv5Beta = true)
        val service = object { fun isDualPlayEnabled() = true }
        for (type in listOf(5, 10, 11)) {
            for ((settings, broker) in listOf(stock to null, unlocked to service)) {
                val helper = Helper(mService = broker)
                val cache = CachedState(broker)
                helper.correctCodecState(settings, type, stateMachine = false)
                cache.correctCodecState(settings, type, stateMachine = true)
                assertEquals(0, helper.mCurCodecId)
                assertEquals(0, cache.mCurCodecId)
            }
        }
    }

    @Test fun restoresIdsAndDiscardsOnlyDisallowedCachedOffload() {
        val s = CodecSettings(lhdcv5Supported = false, unlockLhdcv5Beta = true, unlockAptxLl = true,
            unlockAptxAdaptive = true, offloadAac = true)
        for ((type, expected) in mapOf(11 to CodecPolicy.CODEC_UNKNOWN, 10 to CodecPolicy.CODEC_UNKNOWN,
            6 to CodecPolicy.CODEC_UNKNOWN, 5 to CodecPolicy.CODEC_APTX_ADAPTIVE, 1 to CodecPolicy.CODEC_AAC)) {
            val helper = Helper()
            helper.correctCodecState(s, type, stateMachine = false)
            assertEquals(expected, helper.mCurCodecId)
            val cache = CachedState()
            cache.correctCodecState(s.copy(masterEnabled = false), type, stateMachine = true)
            assertEquals(0, cache.mCurCodecId)
            assertEquals(1, cache.mOffloadMode)
            cache.correctCodecState(s, type, stateMachine = true)
            assertEquals(expected, cache.mCurCodecId)
            assertEquals(if (type == 1 || type == 5) 1 else 0, cache.mOffloadMode)
        }
        val cache = CachedState()
        cache.correctCodecState(s.copy(sbcXqMode = SbcXqMode.AUTO), 0, stateMachine = true)
        assertEquals(0, cache.mOffloadMode)
        cache.correctCodecState(s, 1, stateMachine = true)
        assertEquals(0, cache.mOffloadMode)
    }

    @Test fun resolvesOptionalCodecSyncAndItsCallersAcrossTheStateMachineAndService() {
        val service = Service::class.java
        val device = BluetoothDevice::class.java
        val update = service.getDeclaredMethod("updateOptionalCodecsSupport", device)
        assertEquals(update, symbols.updateOptionalCodecsSupport())
        assertEquals(service.getDeclaredMethod("enableOptionalCodecs", device), symbols.enableOptionalCodecs())
        assertEquals(setOf(update, service.getDeclaredMethod("connectionStateChanged", device, Integer.TYPE),
            StateMachine::class.java.getDeclaredMethod("processCodecConfigEvent", String::class.java),
            symbols.stateMachineCodecConfigEvent(),
            StateMachine.Connected::class.java.getDeclaredMethod("enter"),
            ServiceBinder::class.java.getDeclaredMethod("enableOptionalCodecs", device)),
            symbols.optionalCodecCallers().toSet())
        val missing = A2dpSymbols(javaClass.classLoader!!)
        assertEquals(null, missing.updateOptionalCodecsSupport())
        assertEquals(null, missing.enableOptionalCodecs())
        assertTrue(missing.optionalCodecCallers().isEmpty())
    }

    private abstract class SinkService {
        fun start() = true
        fun cleanup() = Unit
        fun stop() = true
        abstract fun cleanup(force: Boolean)

        companion object {
            @JvmStatic fun stop(reason: String) = reason
        }
    }

    private interface AudioUpdate<T> {
        fun updateBtDevToAudio(device: T)
    }

    private abstract class SourceHelper : AudioUpdate<String> {
        private fun notifyHalSwitchInAdvance(device: BluetoothDevice, offload: Boolean, status: BluetoothCodecStatus) = Unit
        private fun setReconfigA2dp(delay: Int) = Unit
        fun setReconfigA2dp(delay: Long) = Unit
        override fun updateBtDevToAudio(device: String) = Unit
        abstract fun updateBtDevToAudio(index: Int)

        companion object {
            @JvmStatic fun updateBtDevToAudio() = Unit
        }

        class IntentBroadcastHandler {
            fun handleMessage(message: String) = message
            fun handleMessage() = Unit
            fun handleMessage(first: Int, second: Int) = first + second
        }

        class Other {
            fun handleMessage(message: String) = message
        }
    }

    private abstract class SinkHelper {
        fun changedConnectionState() = Unit
        abstract fun changedConnectionState(index: Int)

        companion object {
            @JvmStatic fun changedConnectionState(reason: String) = reason
        }

        abstract class IntentBroadcastHandler {
            fun handleMessage(message: String) = message
            abstract fun handleMessage(index: Int)

            companion object {
                @JvmStatic fun handleMessage(flag: Boolean) = flag
            }
        }
    }

    private class RenamedHelper {
        class Dispatch(looper: Looper) : Handler(looper) {
            override fun handleMessage(msg: Message) = Unit
        }
    }

    private class Adapter {
        fun allowLowLatencyAudio(allowed: Boolean, device: BluetoothDevice) = allowed
        companion object {
            val instance = Adapter()
            @JvmStatic fun getAdapterService() = instance
        }
    }

    @Test fun resolvesOptionalLatencyGateAndCaller() {
        assertEquals(Adapter::class.java.getDeclaredMethod("allowLowLatencyAudio",
            java.lang.Boolean.TYPE, BluetoothDevice::class.java), symbols.allowLowLatencyAudio())
        assertEquals(listOf(Service::class.java.getDeclaredMethod("updateLowLatencyAudioSupport",
            BluetoothDevice::class.java)), symbols.updateLowLatencyAudioSupportCallers())
        assertEquals(Adapter.instance, symbols.getAdapterService())
    }

    @Test fun resolvesOptionalPeerCheckAndCaller() {
        val service = Service::class.java
        assertEquals(service.getDeclaredMethod("isPeerSupportedCodec", BluetoothDevice::class.java, Integer.TYPE),
            symbols.peerSupportedCodec())
        assertEquals(listOf(service.getDeclaredMethod("setCodecConfigPreference",
            BluetoothDevice::class.java, BluetoothCodecConfig::class.java)), symbols.peerSupportedCodecCallers())
        val missing = A2dpSymbols(javaClass.classLoader!!)
        assertEquals(null, missing.peerSupportedCodec())
        assertTrue(missing.peerSupportedCodecCallers().isEmpty())
    }

    private class CodecType {
        companion object {
            @JvmStatic fun createFromType(type: Int): CodecType? = null
            @JvmStatic fun createFromId(id: Long): CodecType? = null
        }
    }

    private class FrameworkConfig {
        fun similarCodecFeedingParameters(other: BluetoothCodecConfig) = true
        fun sameCodecSpecificParameters(other: BluetoothCodecConfig) = true
        fun setCodecType(type: Int) = this
    }

    @Test fun resolvesOptionalFrameworkAndServiceMethods() {
        val service = Service::class.java
        val config = BluetoothCodecConfig::class.java
        val device = BluetoothDevice::class.java
        assertEquals(service.getDeclaredMethod("isCurrentPeerCodec", device, Integer.TYPE, config),
            symbols.currentPeerCodec())
        assertEquals(listOf(service.getDeclaredMethod("setCodecConfigPreference", device, config)),
            symbols.currentPeerCodecCallers())
        assertEquals(service.getDeclaredMethod("getSupportCodec", device, Integer.TYPE), symbols.supportCodec())
        val factory = CodecType::class.java
        val host = FrameworkConfig::class.java
        val framework = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                "android.bluetooth.BluetoothCodecType" -> factory
                "android.bluetooth.BluetoothCodecConfig", "android.bluetooth.BluetoothCodecConfig\$Builder" -> host
                else -> super.loadClass(name)
            }
        })
        assertEquals(factory.getDeclaredMethod("createFromType", Integer.TYPE), framework.codecTypeCreateFromType())
        assertEquals(factory.getDeclaredMethod("createFromId", java.lang.Long.TYPE), framework.codecTypeCreateFromId())
        assertEquals(listOf(host.getDeclaredMethod("setCodecType", Integer.TYPE)), framework.codecTypeCallers())
        assertEquals(host.getDeclaredMethod("sameCodecSpecificParameters", config), framework.sameCodecSpecificParameters())
        assertEquals(host.getDeclaredMethod("similarCodecFeedingParameters", config), framework.similarCodecFeedingParameters())
    }

    @Test fun missingOptionalSymbolsDoNotAffectRequiredHooks() {
        val missing = A2dpSymbols(object : ClassLoader(null) {
            override fun loadClass(name: String): Class<*> = throw NoClassDefFoundError(name)
        })
        assertEquals(null, missing.allowLowLatencyAudio())
        assertEquals(null, missing.nativeCodecPreference())
        assertEquals(null, missing.notifyHalSwitchInAdvance())
        assertTrue(missing.notifyHalSwitchInAdvanceCallers().isEmpty())
        assertEquals(null, missing.stateMachineCodecConfigEvent())
        assertTrue(missing.stateMachineCodecConfigEventCallers().isEmpty())
        assertEquals(null, missing.nativeSetOffloadMode())
        assertTrue(missing.updateLowLatencyAudioSupportCallers().isEmpty())
        assertEquals(null, missing.getAdapterService())
        assertEquals(null, missing.currentPeerCodec())
        assertTrue(missing.currentPeerCodecCallers().isEmpty())
        assertEquals(null, missing.supportCodec())
        assertEquals(null, missing.codecTypeCreateFromType())
        assertEquals(null, missing.codecTypeCreateFromId())
        assertTrue(missing.codecTypeCallers().isEmpty())
        assertEquals(null, missing.sameCodecSpecificParameters())
        assertEquals(null, missing.similarCodecFeedingParameters())
        val required = setOf("codec.A2dpNativeInterface.init", "codec.A2dpCodecConfig.assignCodecConfigPriorities",
            "codec.A2dpCodecConfig.assignOffloadCodecConfigPriorities")
        val optional = setOf("codec.AdapterService.allowLowLatencyAudio", "codec.A2dpService.isCurrentPeerCodec", "codec.BluetoothCodecType.createFromType",
            "codec.BluetoothCodecType.createFromId", "codec.BluetoothCodecConfig.sameCodecSpecificParameters")
        assertTrue(hooksReady(required))
        assertTrue(hooksReady(required + optional))
        for (id in required) assertFalse(hooksReady(required - id + optional))
    }

    private class CodecConfig() {
        fun enableOptionalCodecs() = Unit
        fun disableOptionalCodecs() = Unit
        fun setEnableLdacMode() = Unit
        fun setEnableScalableUhqMode() = Unit
        constructor(index: Int) : this() { require(index >= 0) }
    }

    private interface Preference<T> {
        fun setCodecConfigPreference(value: T)
    }

    private abstract class ServiceBinder : Preference<String> {
        fun enableOptionalCodecs(device: BluetoothDevice) = Unit
        override fun setCodecConfigPreference(value: String) = Unit
        abstract fun setCodecConfigPreference(value: Int)
        companion object {
            @JvmStatic fun setCodecConfigPreference() = Unit
        }
    }

    @Test fun preferenceCallersExcludeStaticAbstractAndBridgeMethods() {
        val method = ServiceBinder::class.java.getDeclaredMethod("setCodecConfigPreference", String::class.java)
        assertEquals(listOf(method), symbols.codecPreferenceCallers())
        assertTrue(A2dpSymbols(javaClass.classLoader!!).codecPreferenceCallers().isEmpty())
    }

    private val symbols = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.bluetooth.a2dp.A2dpNativeInterface" -> NativeInterface::class.java
            "com.android.bluetooth.a2dp.A2dpServiceBinder" -> ServiceBinder::class.java
            "com.android.bluetooth.a2dp.A2dpStateMachine" -> StateMachine::class.java
            "com.android.bluetooth.a2dp.A2dpStateMachine\$Connected" -> StateMachine.Connected::class.java
            "com.android.bluetooth.btservice.AdapterService" -> Adapter::class.java
            "com.android.bluetooth.a2dp.A2dpService" -> Service::class.java
            "com.android.bluetooth.a2dpsink.A2dpSinkService" -> SinkService::class.java
            A2dpTarget.EVENT.className -> SourceHelper::class.java
            A2dpTarget.AUTO_OFF.className -> SinkHelper::class.java
            A2dpTarget.PRIORITIES.className -> CodecConfig::class.java
            "${A2dpTarget.EVENT.className}\$IntentBroadcastHandler" -> SourceHelper.IntentBroadcastHandler::class.java
            "${A2dpTarget.AUTO_OFF.className}\$IntentBroadcastHandler" -> SinkHelper.IntentBroadcastHandler::class.java
            else -> super.loadClass(name)
        }
    })

    private fun checkCallers(owner: String, name: String, vararg expected: Executable) {
        val callers = symbols.inlineCallers(owner, name)
        assertEquals(expected.size, callers.size)
        assertEquals(expected.toSet(), callers.toSet())
    }

    @Test fun sourceIncludesConstructorsAndLegacyStartAndSkipsBridgeGetter() {
        val host = Service::class.java
        checkCallers("A2dpNativeInterface", "init", *host.declaredConstructors, host.getDeclaredMethod("start"))
        assertTrue(host.declaredMethods.any { it.isBridge && it.name == "getSupportedCodecTypes" })
        checkCallers("A2dpNativeInterface", "getSupportedCodecTypes", host.getDeclaredMethod("getSupportedCodecTypes"))
        checkCallers("A2dpNativeInterface", "cleanup")
    }

    @Test fun sinkSeparatesStartFromCleanupAndStop() {
        val host = SinkService::class.java
        checkCallers("A2dpSinkNativeInterface", "init", *host.declaredConstructors, host.getDeclaredMethod("start"))
        checkCallers("A2dpSinkNativeInterface", "cleanup", host.getDeclaredMethod("cleanup"), host.getDeclaredMethod("stop"))
        checkCallers("A2dpSinkNativeInterface", "getSupportedCodecTypes")
    }

    @Test fun codecChecksShareOnlyTheConcreteHelperUpdate() {
        val helper = SourceHelper::class.java
        assertTrue(helper.declaredMethods.any { it.isBridge && it.name == "updateBtDevToAudio" })
        val expected = listOf(helper.getDeclaredMethod("updateBtDevToAudio", String::class.java))
        assertEquals(helper.getDeclaredMethod("setReconfigA2dp", Integer.TYPE), symbols.setReconfigA2dp())
        assertEquals(expected, symbols.setReconfigA2dpCallers())
        for (target in listOf(A2dpTarget.SUPPORTED, A2dpTarget.NEXT, A2dpTarget.HQ)) {
            assertEquals(expected, symbols.inlineCallers(target, Service::class.java))
        }
    }

    @Test fun eventAndAutoOffFindEachConcreteCallerOnce() {
        val event = SourceHelper.IntentBroadcastHandler::class.java.getDeclaredMethod("handleMessage", String::class.java)
        val stop = SinkHelper.IntentBroadcastHandler::class.java.getDeclaredMethod("handleMessage", String::class.java)
        val change = SinkHelper::class.java.getDeclaredMethod("changedConnectionState")
        assertEquals(listOf(event), symbols.inlineCallers(A2dpTarget.EVENT))
        assertEquals(listOf(change, stop), symbols.inlineCallers(A2dpTarget.AUTO_OFF))
    }

    @Test fun resolvedHostWorksWithoutStandardNames() {
        val missing = A2dpSymbols(javaClass.classLoader!!)
        val dispatch = RenamedHelper.Dispatch::class.java.getDeclaredMethod("handleMessage", Message::class.java)
        assertEquals(listOf(dispatch), missing.inlineCallers(A2dpTarget.EVENT, RenamedHelper::class.java))
        assertEquals(symbols.inlineCallers(A2dpTarget.AUTO_OFF),
            missing.inlineCallers(A2dpTarget.AUTO_OFF, SinkHelper::class.java))
        for (target in listOf(A2dpTarget.PRIORITIES, A2dpTarget.OFFLOAD)) {
            val expected = CodecConfig::class.java.declaredConstructors.toMutableSet<Executable>()
            if (target == A2dpTarget.PRIORITIES) expected += CodecConfig::class.java.declaredMethods
            assertEquals(expected, symbols.inlineCallers(target).toSet())
            assertEquals(expected, missing.inlineCallers(target, CodecConfig::class.java).toSet())
        }
    }

    @Test fun failedClassLoadsDoNotPreventOtherCallers() {
        val partial = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> = when (name) {
                A2dpTarget.EVENT.className -> throw NoClassDefFoundError(name)
                "${A2dpTarget.EVENT.className}\$IntentBroadcastHandler" -> SourceHelper.IntentBroadcastHandler::class.java
                "${A2dpTarget.AUTO_OFF.className}\$IntentBroadcastHandler" -> throw LinkageError(name)
                else -> super.loadClass(name)
            }
        })
        assertEquals(symbols.inlineCallers(A2dpTarget.EVENT), partial.inlineCallers(A2dpTarget.EVENT))
        assertEquals(symbols.inlineCallers(A2dpTarget.AUTO_OFF),
            partial.inlineCallers(A2dpTarget.AUTO_OFF, SinkHelper::class.java))
    }

    @Test fun missingServicesAndUnknownTargetsAreOptional() {
        val missing = A2dpSymbols(javaClass.classLoader!!)
        assertEquals(null, missing.setReconfigA2dp())
        assertTrue(missing.setReconfigA2dpCallers().isEmpty())
        for (target in A2dpTarget.entries) assertTrue(missing.inlineCallers(target).isEmpty())
        assertTrue(missing.inlineCallers("A2dpNativeInterface", "init").isEmpty())
        assertTrue(missing.inlineCallers("A2dpSinkNativeInterface", "cleanup").isEmpty())
        checkCallers("Unknown", "init")
        checkCallers("A2dpNativeInterface", "unknown")
    }
}
