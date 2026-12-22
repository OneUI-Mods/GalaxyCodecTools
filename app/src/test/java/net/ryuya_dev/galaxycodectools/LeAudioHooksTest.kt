package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Optional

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
        private fun deviceConnected(device: Any) = Unit
        fun deviceConnected(device: Any, groupId: Int) = Unit
        fun processInitProfilePriorities() = Unit
        private fun processGameImportanceChange(uid: Int) = Unit
        fun onUidImportance(uid: Int, importance: Int) = Unit
    }

    private class PhonePolicy {
        private fun processInitProfilePriorities(device: Any, uuids: Array<Config>) = Unit
        fun onUuidsDiscovered(device: Any, uuids: Array<Config>) = Unit
        fun deviceConnected(device: Any) = Unit
    }

    private class Android17Adapter {
        val leAudio = Service()
        val a2dp = Service()
        fun getLeAudioService() = Optional.of(leAudio)
        fun getA2dpService() = Optional.of(a2dp)
        fun getGattService() = Optional.empty<Service>()

        companion object {
            val instance = Android17Adapter()
            @JvmStatic fun deprecatedGetAdapterService() = instance
        }
    }

    private object LegacyLeAudioService {
        @JvmStatic fun getLeAudioService() = this
    }

    private fun profileLoader(leAudio: Class<*> = Service::class.java) = object : ClassLoader(javaClass.classLoader) {
        override fun loadClass(name: String): Class<*> = when (name) {
            "com.android.bluetooth.btservice.AdapterService" -> Android17Adapter::class.java
            "com.android.bluetooth.le_audio.LeAudioService" -> leAudio
            "com.android.bluetooth.a2dp.A2dpService", "com.android.bluetooth.gatt.GattService" -> Service::class.java
            else -> super.loadClass(name)
        }
    }

    private val native = Native::class.java
    private val first = native.getDeclaredMethod("init", Integer.TYPE, arrayType)
    private val second = native.getDeclaredMethod("init", arrayType, java.lang.Boolean.TYPE)
    private val extended = native.getDeclaredMethod("init", Integer.TYPE, arrayType, arrayType, Any::class.java)

    private class FallbackSession {
        private val capability = LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, sampleRate = LeAudioPolicy.SAMPLE_RATE_48000,
            channelCount = LeAudioPolicy.CHANNEL_COUNT_1, frameDuration = LeAudioPolicy.FRAME_10000)
        var current: LeAudioCodecSpec? = null
        val sent = mutableListOf<LeAudioCodecSpec>()
        val timers = mutableListOf<Runnable>()
        var clears = 0
        private fun candidates() = LeAudioPolicy.selectPreferredOutputs(
            listOf(capability), current, LeAudioMode.HIGH_QUALITY, false)

        val queue = LeAudioPreferenceQueue(candidates(), { timer, delay ->
            assertEquals(1_500L, delay)
            assertTrue(timers.isEmpty())
            timers.add(timer)
        }, { timers.remove(it) })

        fun reconcile() {
            queue.confirm(current)
            queue.advance(candidates(), { sent.add(it) }, { clears++ }, ::reconcile)
        }

        fun expire() = timers.removeAt(0).run()
    }

    @Test fun checkingCandidatesBeforeMuteNeverConsumesOrReordersThem() {
        val first = LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, octetsPerFrame = 155)
        val second = first.copy(octetsPerFrame = 120)
        val candidates = listOf(first, second)
        val timers = mutableListOf<Runnable>()
        val queue = LeAudioPreferenceQueue(candidates, { timer, _ -> timers.add(timer) }, { timers.remove(it) })
        val sent = mutableListOf<LeAudioCodecSpec>()
        repeat(2) {
            assertFalse(queue.hasNext(emptyList()))
            assertTrue(queue.hasNext(listOf(second)))
            assertTrue(queue.hasNext(candidates))
        }
        queue.advance(candidates, { sent.add(it) }, { error("候補あり") }, {})
        assertEquals(listOf(first), sent)
        assertFalse(queue.hasNext(candidates))
        assertFalse(queue.finishIfExhausted(emptyList()))
        timers.removeAt(0).run()
        assertFalse(queue.hasNext(listOf(first)))
        assertTrue(queue.hasNext(listOf(second.copy(priority = LeAudioPolicy.CODEC_PRIORITY_HIGHEST))))
        assertFalse(queue.finishIfExhausted(candidates))
        queue.advance(candidates, { sent.add(it) }, { error("候補あり") }, {})
        assertEquals(candidates, sent)
        queue.confirm(second)
        assertTrue(timers.isEmpty())
        assertFalse(queue.hasNext(candidates))
        assertFalse(queue.finishIfExhausted(candidates))
    }

    @Test fun exhaustedFallbackCanClearOnceWithoutStartingAnotherMute() {
        val candidate = LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, octetsPerFrame = 155)
        val other = candidate.copy(octetsPerFrame = 120)
        val candidates = listOf(candidate, other)
        for (remaining in listOf(emptyList<LeAudioCodecSpec>(), listOf(candidate))) {
            val timers = mutableListOf<Runnable>()
            val queue = LeAudioPreferenceQueue(candidates, { timer, _ -> timers.add(timer) }, { timers.remove(it) })
            queue.advance(candidates, { assertEquals(candidate, it) }, { error("反映待ち") }, {})
            assertFalse(queue.finishIfExhausted(remaining))
            timers.removeAt(0).run()
            assertFalse(queue.hasNext(remaining))
            assertTrue(queue.finishIfExhausted(remaining))
            assertFalse(queue.finishIfExhausted(remaining))
            assertFalse(queue.hasNext(candidates))
        }
    }

    @Test fun eachTimeoutAdvancesOnceAndExhaustionClearsOnlyOnce() {
        val session = FallbackSession()
        session.reconcile()
        for (size in listOf(155, 120, 100)) {
            val timer = session.timers.single()
            session.reconcile()
            assertSame(timer, session.timers.single())
            assertEquals(size, session.sent.last().octetsPerFrame)
            assertEquals(0, session.clears)
            session.expire()
            timer.run()
        }
        session.reconcile()
        assertEquals(listOf(155, 120, 100), session.sent.map { it.octetsPerFrame })
        assertEquals(1, session.clears)
        assertTrue(session.timers.isEmpty())
    }

    @Test fun confirmedFallbackCancelsItsTimerAndIgnoresStaleCallbacks() {
        val session = FallbackSession()
        session.reconcile()
        session.expire()
        val timer = session.timers.single()
        val target = session.sent.last()
        session.queue.confirm(target.copy(channelCount = LeAudioPolicy.CHANNEL_COUNT_2))
        assertSame(timer, session.timers.single())
        session.current = target.copy(priority = 0, maxOctetsPerFrame = 120)
        session.queue.confirm(session.current)
        assertTrue(session.timers.isEmpty())
        timer.run()
        session.reconcile()
        assertEquals(listOf(155, 120), session.sent.map { it.octetsPerFrame })
        assertEquals(0, session.clears)
    }

    @Test fun newerCurrentConfigurationLimitsAnAlreadyRunningQueue() {
        val session = FallbackSession()
        session.reconcile()
        session.current = session.sent.single().copy(octetsPerFrame = 120)
        session.reconcile()
        session.expire()
        session.current = null
        session.reconcile()
        assertEquals(155, session.sent.single().octetsPerFrame)
        assertEquals(1, session.clears)
        assertTrue(session.timers.isEmpty())
    }

    @Test fun cancellingAnOldSessionCannotRunTheNextGroupsTimer() {
        val previous = FallbackSession()
        previous.reconcile()
        val stale = previous.timers.single()
        previous.queue.cancel()
        assertTrue(previous.timers.isEmpty())
        val active = FallbackSession()
        active.reconcile()
        stale.run()
        previous.reconcile()
        assertEquals(1, previous.sent.size)
        assertEquals(0, previous.clears)
        assertEquals(1, active.timers.size)
        assertEquals(1, active.sent.size)
    }

    @Test fun rejectedTimerClearsTheUnmonitoredRequestOnce() {
        val candidates = listOf(LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, octetsPerFrame = 120))
        val queue = LeAudioPreferenceQueue(candidates, { _, _ -> false }, {})
        val sent = mutableListOf<LeAudioCodecSpec>()
        var clears = 0
        repeat(2) {
            queue.advance(candidates, { sent.add(it) }, { clears++ }, { error("予約失敗後の再試行") })
        }
        assertEquals(candidates, sent)
        assertEquals(1, clears)
    }

    @Test fun autoOrOffClearsOnceEvenWhenThereWereNoSelectableCodecs() {
        val state = LeAudioPreferenceState()
        state.modeChanged(wasEnabled = false, enabled = false)
        assertFalse(state.needsClear(1))
        state.modeChanged(wasEnabled = true, enabled = false)
        assertTrue(state.needsClear(1))
        state.cleared(1)
        state.modeChanged(wasEnabled = false, enabled = false)
        assertFalse(state.needsClear(1))
        assertFalse(state.needsClear(2))
    }

    @Test fun requestedGroupsSurviveReloadAndAnExhaustedGroupIsAlreadyClear() {
        val state = LeAudioPreferenceState()
        state.sent(1)
        state.sent(2)
        state.cleared(1)
        state.modeChanged(wasEnabled = true, enabled = false)
        val restored = LeAudioPreferenceState()
        restored.restore(state.reloadState())
        assertFalse(restored.needsClear(1))
        assertTrue(restored.needsClear(2))
        restored.cleared(2)
        assertFalse(restored.needsClear(2))
        restored.modeChanged(wasEnabled = false, enabled = true)
        restored.sent(1)
        restored.modeChanged(wasEnabled = true, enabled = false)
        assertTrue(restored.needsClear(1))
    }

    @Test fun selectableDiagnosticsKeepBothDirectionsAcrossLongLines() {
        val specs = (1..32).map { LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, octetsPerFrame = it) }
        val lines = leAudioSelectableLines(7, specs.take(20), specs.drop(20))
        assertTrue(lines.size > 1)
        assertTrue(lines.all { it.length < 960 && it.startsWith("group=7 out=[") && "] in=[" in it })
        val octets = lines.flatMap { line -> Regex("octets=([0-9]+)").findAll(line).map { it.groupValues[1].toInt() } }
        assertEquals((1..32).toList(), octets)
    }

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

    @Test fun policyCallersMatchOnlyTheExpectedOwnersAndAvailableMethods() {
        val phonePolicy = PhonePolicy::class.java
        val service = Service::class.java
        val priorities = phonePolicy.getDeclaredMethod("processInitProfilePriorities", Any::class.java, arrayType)
        val connected = setOf(
            service.getDeclaredMethod("deviceConnected", Any::class.java),
            service.getDeclaredMethod("deviceConnected", Any::class.java, Integer.TYPE),
        )
        assertEquals(connected + priorities, leAudioPolicyCallers(phonePolicy, service).toSet())
        assertEquals(listOf(priorities), leAudioPolicyCallers(phonePolicy, null))
        assertEquals(connected, leAudioPolicyCallers(null, service).toSet())
        assertTrue(leAudioPolicyCallers(null, null).isEmpty())
        assertTrue(leAudioPolicyCallers(native, Incompatible::class.java).isEmpty())
    }

    @Test fun android17ResolvesOptionalProfilesWithoutStaticProfileGetters() {
        val loader = profileLoader()
        val adapter = Android17Adapter.instance
        assertSame(adapter, loader.adapterService())
        assertSame(adapter.leAudio,
            loader.profileService("le_audio.LeAudioService", "getLeAudioService", "getLeAudioService"))
        assertSame(adapter.a2dp, loader.profileService("a2dp.A2dpService", "getA2dpService", "getA2dpService"))
        assertNull(loader.profileService("gatt.GattService", "getGattService", "getGattService"))
    }

    @Test fun profileLookupReusesTheSuppliedAdapter() {
        val adapter = Android17Adapter()
        assertSame(adapter.a2dp,
            profileLoader().profileService("a2dp.A2dpService", "getA2dpService", "getA2dpService", adapter))
    }

    @Test fun staticProfileGetterTakesPrecedenceOverAdapter() {
        val loader = profileLoader(LegacyLeAudioService::class.java)
        assertSame(LegacyLeAudioService,
            loader.profileService("le_audio.LeAudioService", "getLeAudioService", "getLeAudioService"))
    }

    @Test fun probeRequiresAscsOnTheRequestedDeviceBeforeTheDeadline() {
        var timedOut: PendingLeAudioProbe? = null
        val probe = PendingLeAudioProbe("first", 1_000L) { timedOut = it }
        val ascs = listOf(LeAudioPolicy.UUID_LE_AUDIO)
        assertFalse(probe.accepts("second", ascs, 1_001L))
        assertFalse(probe.accepts("first", listOf(LeAudioPolicy.UUID_BASS), 1_002L))
        assertTrue(probe.accepts("first", ascs, 25_999L))
        assertFalse(probe.accepts("first", ascs, 26_000L))
        val retry = PendingLeAudioProbe("first", 25_000L) { timedOut = it }
        probe.run()
        assertSame(probe, timedOut)
        assertTrue(retry.accepts("first", ascs, 26_000L))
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
