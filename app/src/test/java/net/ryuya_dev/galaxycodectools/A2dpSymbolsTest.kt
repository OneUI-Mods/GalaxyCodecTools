package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Executable

class A2dpSymbolsTest {
    private interface Source<T> {
        fun getSupportedCodecTypes(): T
    }

    private abstract class Service() : Source<List<String>> {
        constructor(enabled: Boolean) : this() { if (enabled) start() }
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

    private val symbols = A2dpSymbols(object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.bluetooth.a2dp.A2dpService" -> Service::class.java
            "com.android.bluetooth.a2dpsink.A2dpSinkService" -> SinkService::class.java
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

    @Test fun missingServicesAndUnknownTargetsAreOptional() {
        val missing = A2dpSymbols(javaClass.classLoader!!)
        assertTrue(missing.inlineCallers("A2dpNativeInterface", "init").isEmpty())
        assertTrue(missing.inlineCallers("A2dpSinkNativeInterface", "cleanup").isEmpty())
        checkCallers("Unknown", "init")
        checkCallers("A2dpNativeInterface", "unknown")
    }
}
