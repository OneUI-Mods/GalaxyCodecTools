package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LeAudioHooksTest {
    private class Config
    private val arrayType = Array<Config>::class.java

    private class Native {
        fun init(configs: Array<Config>) = Unit
        fun init(id: Int, configs: Array<Config>) = Unit
        fun init(configs: Array<Config>, enabled: Boolean) = Unit
        fun init(id: Int, configs: Array<Config>, other: Array<Config>, context: Any?) = Unit
        private fun setInGame(enabled: Boolean) = Unit
    }

    private class Incompatible {
        fun init(configs: Array<Config>) = true
        fun init(config: Config) = Unit
        fun init(configs: Array<Any>) = Unit
        fun initialize(configs: Array<Config>) = Unit
        fun setInGame(enabled: Boolean?) = Unit
    }

    private class Service {
        constructor()
        constructor(id: Int)
        fun start() = Unit
        fun start(enabled: Boolean) = Unit
        fun stop() = Unit
        private fun processGameImportanceChange(uid: Int) = Unit
        fun onUidImportance(uid: Int, importance: Int) = Unit
    }

    private val native = Native::class.java
    private val first = native.getDeclaredMethod("init", Integer.TYPE, arrayType)
    private val second = native.getDeclaredMethod("init", arrayType, java.lang.Boolean.TYPE)
    private val extended = native.getDeclaredMethod("init", Integer.TYPE, arrayType, arrayType, Any::class.java)

    @Test fun onlyOffAndTurningOffResetLeAudio() {
        assertTrue(shouldResetLeAudioForAdapterState(BluetoothAdapter.STATE_OFF))
        assertTrue(shouldResetLeAudioForAdapterState(BluetoothAdapter.STATE_TURNING_OFF))
        assertFalse(shouldResetLeAudioForAdapterState(BluetoothAdapter.STATE_TURNING_ON))
        assertFalse(shouldResetLeAudioForAdapterState(BluetoothAdapter.STATE_ON))
    }

    @Test fun shortestMatchingVoidInitWinsAndTiesKeepLookupOrder() {
        val single = native.getDeclaredMethod("init", arrayType)
        val init = LeAudioInit(arrayOf(extended, first, second, single), arrayType)
        assertEquals(single, init.method)
        assertEquals(0, init.configIndex)
        assertEquals(first, LeAudioInit(arrayOf(extended, first, second), arrayType).method)
        assertEquals(second, LeAudioInit(arrayOf(second, first, extended), arrayType).method)
    }

    @Test fun incompatibleSignaturesCannotReplaceARequiredInit() {
        val invalid = Incompatible::class.java.declaredMethods
        assertEquals(first, LeAudioInit(invalid + first, arrayType).method)
        assertThrows(NoSuchMethodException::class.java) { LeAudioInit(invalid, arrayType) }
    }

    @Test fun onlyFirstConfigArrayChangesAndOriginalArgumentsStayIntact() {
        val init = LeAudioInit(arrayOf(extended), arrayType)
        val original = arrayOf(Config())
        val other = arrayOf(Config())
        val replacement = arrayOf(Config(), Config())
        val args = listOf(42, original, other, null)
        val updated = init.updatedArgs(args, replacement)
        assertEquals(1, init.configIndex)
        assertEquals(args.size, updated.size)
        assertEquals(42, updated[0])
        assertSame(replacement, updated[1])
        assertSame(other, updated[2])
        assertNull(updated[3])
        assertSame(original, args[1])
    }

    @Test fun initCallersIncludeOnlyConstructorsAndStartOverloads() {
        val service = Service::class.java
        val callers = leAudioInitCallers(service)
        assertEquals(4, callers.size)
        assertEquals(setOf(
            service.getDeclaredConstructor(),
            service.getDeclaredConstructor(Integer.TYPE),
            service.getDeclaredMethod("start"),
            service.getDeclaredMethod("start", java.lang.Boolean.TYPE),
        ), callers.toSet())
    }

    @Test fun gameCallersIncludeOnlyGameImportanceHandlers() {
        val service = Service::class.java
        val callers = leAudioGameCallers(service)
        assertEquals(2, callers.size)
        assertEquals(setOf(
            service.getDeclaredMethod("processGameImportanceChange", Integer.TYPE),
            service.getDeclaredMethod("onUidImportance", Integer.TYPE, Integer.TYPE),
        ), callers.toSet())
        assertTrue(leAudioGameCallers(Native::class.java).isEmpty())
    }

    @Test fun missingPrimitiveGameMethodDoesNotCountAsRegistrationFailure() {
        for (owner in listOf(Any::class.java, Incompatible::class.java)) {
            val game = leAudioGameMethod(owner)
            assertNull(game)
            assertEquals("installed", leAudioHookStatus(4, game != null))
            assertEquals("partial", leAudioHookStatus(3, game != null))
            assertEquals("unmatched", leAudioHookStatus(0, game != null))
        }
        val game = leAudioGameMethod(native)
        assertEquals(native.getDeclaredMethod("setInGame", java.lang.Boolean.TYPE), game)
        assertEquals("installed", leAudioHookStatus(5, game != null))
        assertEquals("partial", leAudioHookStatus(4, game != null))
        assertEquals("unmatched", leAudioHookStatus(0, game != null))
    }
}
