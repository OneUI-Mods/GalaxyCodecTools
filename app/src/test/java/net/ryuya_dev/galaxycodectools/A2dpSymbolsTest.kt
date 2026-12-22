package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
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
    private interface Source<T> {
        fun getSupportedCodecTypes(): T
    }

    private abstract class Service() : Source<List<String>> {
        constructor(enabled: Boolean) : this() { if (enabled) start() }
        fun updateLowLatencyAudioSupport(device: BluetoothDevice) = Unit
        fun isCurrentPeerCodec(device: BluetoothDevice, type: Int, config: BluetoothCodecConfig?) = config != null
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
            "com.android.bluetooth.a2dp.A2dpServiceBinder" -> ServiceBinder::class.java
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
