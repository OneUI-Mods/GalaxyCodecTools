package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothAdapter
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Optional

class LeAudioHooksTest {
    @Test fun inputHookChangesOnlyTheNewDirectionsAndNeverMutatesStockArguments() {
        val device = Any()
        val args = listOf(device, 4, 3, 3)
        assertNull(leAudioInputArgs(false, args))
        assertNull(leAudioInputArgs(true, listOf(device, 4, 3, 1)))
        assertNull(leAudioInputArgs(true, listOf(device, 4, 3, null)))
        assertEquals(listOf(device, 4, 3, 1), leAudioInputArgs(true, args)?.toList())
        assertEquals(3, args.last())
        assertEquals(listOf(null, 4, 2, 0), leAudioInputArgs(true, listOf(null, 4, 2, 2))?.toList())
    }

    private class Config
    private val arrayType = Array<Config>::class.java

    private class Device
    private class ConnectionInfo(val suppressNoisy: Boolean, val output: Boolean) {
        companion object {
            @JvmStatic fun createLeAudioInfo(suppressNoisy: Boolean, output: Boolean) =
                ConnectionInfo(suppressNoisy, output)
        }
    }

    private class InputService {
        var mActiveAudioInDevice: Device? = Device()
        var mActiveAudioOutDevice: Device? = Device()
        val mAudioManager = Manager()
        class Group(val mDirection: Int)
        var group: Group? = Group(3)
        var activeId: Int? = null
        fun getActiveGroupId() = activeId
        fun getGroupId(device: Device) = if (device === mActiveAudioOutDevice) 7 else -1
        private fun getGroupDescriptor(groupId: Int) = group.takeIf { groupId == 7 }

        class Manager {
            val removed = mutableListOf<Device>()
            val added = mutableListOf<Device>()
            var onRemove: () -> Unit = {}
            var onAdd: () -> Unit = {}
            fun handleBluetoothActiveDeviceChanged(next: Device?, previous: Device?, info: ConnectionInfo) {
                check(!info.suppressNoisy && !info.output)
                if (next == null) {
                    onRemove()
                    removed.add(requireNotNull(previous))
                } else {
                    check(previous == null)
                    onAdd()
                    added.add(next)
                }
            }
        }
    }

    @Test fun activeInputIsClearedOnceWithoutDisturbingPlaybackOrANewerDevice() {
        val loader = profileLoader()
        val service = InputService()
        val input = service.mActiveAudioInDevice
        val output = service.mActiveAudioOutDevice
        unregisterLeAudioInput(loader, service) { false }
        assertSame(input, service.mActiveAudioInDevice)
        assertTrue(service.mAudioManager.removed.isEmpty())
        service.mAudioManager.onRemove = { check(service.mActiveAudioInDevice == null) }
        unregisterLeAudioInput(loader, service) { true }
        unregisterLeAudioInput(loader, service) { true }
        assertEquals(listOf(input), service.mAudioManager.removed)
        assertNull(service.mActiveAudioInDevice)
        assertSame(output, service.mActiveAudioOutDevice)
        val replacement = Device()
        service.mActiveAudioInDevice = input
        service.mAudioManager.onRemove = { service.mActiveAudioInDevice = replacement }
        unregisterLeAudioInput(loader, service) { true }
        assertSame(replacement, service.mActiveAudioInDevice)
        assertSame(output, service.mActiveAudioOutDevice)
    }

    @Test fun failedRemovalRestoresOnlyTheInputThatWasClearedBeforeNotification() {
        val loader = profileLoader()
        val service = InputService()
        val previous = requireNotNull(service.mActiveAudioInDevice)
        val replacement = Device()
        val observed = mutableListOf<Device?>()
        for (next in listOf(null, replacement)) {
            service.mAudioManager.onRemove = {
                observed.add(service.mActiveAudioInDevice)
                service.mActiveAudioInDevice = next
                error("解除通知に失敗しました")
            }
            unregisterLeAudioInput(loader, service) { true }
            assertSame(next ?: previous, service.mActiveAudioInDevice)
        }
        assertEquals(listOf(null, null), observed)
        assertTrue(service.mAudioManager.removed.isEmpty())
    }

    @Test fun maskedSameGroupUpdateNotifiesOnlyWhenStockSilentlyClearsAnExistingInput() {
        val loader = profileLoader()
        val service = InputService()
        val previous = requireNotNull(service.mActiveAudioInDevice)
        val output = service.mActiveAudioOutDevice
        val args = listOf(output, 7, 3, 3)
        var calls = 0
        fun update(next: Device?, result: Boolean, disabled: Boolean = true) {
            val returned = updateLeAudioInput(loader, service, disabled, args) { updated ->
                calls++
                if (disabled) assertEquals(listOf(output, 7, 3, 1), updated?.toList()) else assertNull(updated)
                service.mActiveAudioInDevice = next
                result
            }
            assertEquals(result, returned)
            assertSame(next, service.mActiveAudioInDevice)
        }
        update(previous, false)
        update(Device(), false)
        update(null, true)
        update(null, false)
        service.mActiveAudioInDevice = previous
        update(null, false, disabled = false)
        assertTrue(service.mAudioManager.removed.isEmpty())
        service.mActiveAudioInDevice = previous
        update(null, false)
        assertEquals(listOf(previous), service.mAudioManager.removed)
        assertSame(output, service.mActiveAudioOutDevice)
        assertEquals(6, calls)
    }

    @Test fun disablingThenEnablingTheMicRestoresInputOnceOnThePlayingDevice() {
        val loader = profileLoader()
        val service = InputService()
        val input = service.mActiveAudioInDevice
        val output = requireNotNull(service.mActiveAudioOutDevice)
        val manager = service.mAudioManager
        manager.onAdd = { check(service.mActiveAudioInDevice === output) }
        unregisterLeAudioInput(loader, service) { true }
        assertNull(service.mActiveAudioInDevice)
        assertEquals(listOf(input), manager.removed)
        repeat(2) { registerLeAudioInput(loader, service) { true } }
        assertSame(output, service.mActiveAudioInDevice)
        assertSame(output, service.mActiveAudioOutDevice)
        assertEquals(listOf(output), manager.added)
    }

    @Test fun outputOnlyUnknownOrInactiveGroupsNeverRegisterInput() {
        val loader = profileLoader()
        val service = InputService()
        val output = service.mActiveAudioOutDevice
        unregisterLeAudioInput(loader, service) { true }
        for (direction in listOf(1, 0, -1, null)) {
            service.group = direction?.let { InputService.Group(it) }
            registerLeAudioInput(loader, service) { true }
            assertNull(service.mActiveAudioInDevice)
            assertSame(output, service.mActiveAudioOutDevice)
        }
        service.group = InputService.Group(3)
        service.activeId = 8
        registerLeAudioInput(loader, service) { true }
        service.activeId = 7
        service.mActiveAudioOutDevice = null
        registerLeAudioInput(loader, service) { true }
        assertNull(service.mActiveAudioInDevice)
        assertTrue(service.mAudioManager.added.isEmpty())
    }

    @Test fun activeGroupAloneStillRequiresAConfirmedInputDirection() {
        val loader = profileLoader()
        val service = object {
            var mActiveAudioInDevice: Device? = null
            val mActiveAudioOutDevice = Device()
            val mAudioManager = InputService.Manager()
            var group = Optional.empty<InputService.Group>()
            fun getActiveGroupId() = 7
            fun getGroupDescriptor(groupId: Int) = group.also { check(groupId == 7) }
        }
        registerLeAudioInput(loader, service) { true }
        assertNull(service.mActiveAudioInDevice)
        assertTrue(service.mAudioManager.added.isEmpty())
        service.group = Optional.of(InputService.Group(2))
        registerLeAudioInput(loader, service) { true }
        assertSame(service.mActiveAudioOutDevice, service.mActiveAudioInDevice)
        assertEquals(listOf(service.mActiveAudioOutDevice), service.mAudioManager.added)
    }

    @Test fun registrationRechecksTheSettingAndBothDevicesBeforeNotifying() {
        val loader = profileLoader()
        val service = InputService()
        unregisterLeAudioInput(loader, service) { true }
        var checks = 0
        registerLeAudioInput(loader, service) { ++checks == 1 }
        assertNull(service.mActiveAudioInDevice)
        val replacement = Device()
        checks = 0
        registerLeAudioInput(loader, service) {
            if (++checks == 2) service.mActiveAudioOutDevice = replacement
            true
        }
        assertNull(service.mActiveAudioInDevice)
        checks = 0
        registerLeAudioInput(loader, service) {
            if (++checks == 2) service.mActiveAudioInDevice = replacement
            true
        }
        assertSame(replacement, service.mActiveAudioInDevice)
        assertTrue(service.mAudioManager.added.isEmpty())
    }

    @Test fun failedRegistrationRollsBackOnlyTheInputSetByTheHook() {
        val loader = profileLoader()
        val service = InputService()
        unregisterLeAudioInput(loader, service) { true }
        service.mAudioManager.onAdd = { error("登録失敗") }
        registerLeAudioInput(loader, service) { true }
        assertNull(service.mActiveAudioInDevice)
        val replacement = Device()
        service.mAudioManager.onAdd = {
            service.mActiveAudioInDevice = replacement
            error("機器切り替え後に登録失敗")
        }
        registerLeAudioInput(loader, service) { true }
        assertSame(replacement, service.mActiveAudioInDevice)
        assertTrue(service.mAudioManager.added.isEmpty())
    }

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
        fun createBroadcast() = Unit
        fun createBroadcast(name: String) = Unit
        fun connect() = Unit
    }

    private class BassService {
        fun connect(device: Any) = true
        fun createBroadcast() = Unit
    }

    private class PhonePolicy {
        private fun processInitProfilePriorities(device: Any, uuids: Array<Config>) = Unit
        fun onUuidsDiscovered(device: Any, uuids: Array<Config>) = Unit
        fun deviceConnected(device: Any) = Unit
    }

    private class Android17Adapter {
        val leAudio = Service()
        val a2dp = Service()
        val bass = BassService()
        val headset = Service()
        fun getBassClientService() = Optional.of(bass)
        fun getHeadsetService() = Optional.of(headset)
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
            "android.media.BluetoothProfileConnectionInfo" -> ConnectionInfo::class.java
            "com.android.bluetooth.btservice.AdapterService" -> Android17Adapter::class.java
            "com.android.bluetooth.le_audio.LeAudioService" -> leAudio
            "com.android.bluetooth.bass_client.BassClientService" -> BassService::class.java
            "com.android.bluetooth.hfp.HeadsetService" -> Service::class.java
            "com.android.bluetooth.a2dp.A2dpService", "com.android.bluetooth.gatt.GattService" -> Service::class.java
            else -> super.loadClass(name)
        }
    }

    private val native = Native::class.java
    private val first = native.getDeclaredMethod("init", Integer.TYPE, arrayType)
    private val second = native.getDeclaredMethod("init", arrayType, java.lang.Boolean.TYPE)
    private val extended = native.getDeclaredMethod("init", Integer.TYPE, arrayType, arrayType, Any::class.java)

    private class FallbackSession(
        private val mode: LeAudioMode = LeAudioMode.HIGH_QUALITY, var streaming: Boolean = true,
    ) {
        private val capability = LeAudioCodecSpec(LeAudioPolicy.CODEC_LC3, sampleRate = LeAudioPolicy.SAMPLE_RATE_48000,
            bitsPerSample = LeAudioPolicy.BITS_PER_SAMPLE_16, channelCount = LeAudioPolicy.CHANNEL_COUNT_1,
            frameDuration = if (mode == LeAudioMode.LOW_LATENCY) LeAudioPolicy.FRAME_7500 else LeAudioPolicy.FRAME_10000)
        var current: LeAudioCodecSpec? = null
        val sent = mutableListOf<LeAudioCodecSpec>()
        val timers = mutableListOf<Runnable>()
        var clears = 0
        fun candidates() = LeAudioPolicy.selectPreferredOutputs(listOf(capability), current, mode, false)

        val queue = LeAudioPreferenceQueue(candidates(), { timer, delay ->
            assertEquals(1_500L, delay)
            assertTrue(timers.isEmpty())
            timers.add(timer)
        }, { timers.remove(it) })

        fun reconcile() {
            queue.confirm(current)
            queue.advance(candidates(), streaming, { sent.add(it) }, { clears++ }, ::reconcile)
        }

        fun startStreaming() {
            streaming = true
            queue.onStreamingStarted(current, ::reconcile)
        }

        fun expire() = timers.removeAt(0).run()
    }

    private fun idleLowLatencySession() = FallbackSession(LeAudioMode.LOW_LATENCY, streaming = false).apply {
        current = candidates().first().copy(frameDuration = LeAudioPolicy.FRAME_10000, octetsPerFrame = 120)
        reconcile()
    }

    @Test fun idlePreferenceSurvivesRepeatedSelectableCallbacksWithoutStartingAnyTimer() = with(idleLowLatencySession()) {
        assertTrue(queue.waitingForStream)
        assertFalse(queue.hasNext(candidates()))
        assertFalse(queue.finishIfExhausted(emptyList()))
        repeat(3) { reconcile() }
        queue.advance(emptyList(), false, { error("待機中の再送") }, { clears++ }, ::reconcile)
        assertEquals(90, sent.single().octetsPerFrame)
        assertEquals(LeAudioPolicy.FRAME_7500, sent.single().frameDuration)
        assertEquals(0, clears)
        assertTrue(timers.isEmpty())
    }

    @Test fun matchingCodecWhileIdleFinishesTheQueueBeforeStreaming() = with(idleLowLatencySession()) {
        queue.confirm(sent.single().copy(priority = 0))
        assertFalse(queue.waitingForStream)
        startStreaming()
        reconcile()
        assertFalse(queue.hasNext(candidates()))
        assertTrue(timers.isEmpty())
        assertEquals(1, sent.size)
        assertEquals(0, clears)
    }

    @Test fun streamStartWithStoredPreferenceAlreadyAppliedNeedsNoTimer() = with(idleLowLatencySession()) {
        current = sent.single().copy(priority = 0)
        startStreaming()
        assertFalse(queue.waitingForStream)
        current = null
        startStreaming()
        reconcile()
        assertTrue(timers.isEmpty())
        assertEquals(1, sent.size)
        assertEquals(0, clears)
    }

    @Test fun confirmationAfterStreamStartCancelsTheDeferredTimeout() = with(idleLowLatencySession()) {
        current = null
        startStreaming()
        val timer = timers.single()
        assertFalse(queue.waitingForStream)
        current = sent.single().copy(priority = 0)
        queue.confirm(current)
        assertTrue(timers.isEmpty())
        timer.run()
        current = null
        reconcile()
        assertEquals(1, sent.size)
        assertEquals(0, clears)
    }

    @Test fun onlyUnconfirmedStreamingTimeoutsDowngradeThenClearLowLatency() = with(idleLowLatencySession()) {
        current = current?.copy(octetsPerFrame = 100)
        reconcile()
        assertTrue(timers.isEmpty())
        startStreaming()
        for (size in listOf(90, 75)) {
            val timer = timers.single()
            startStreaming()
            reconcile()
            assertSame(timer, timers.single())
            assertEquals(size, sent.last().octetsPerFrame)
            assertEquals(0, clears)
            expire()
            timer.run()
        }
        startStreaming()
        reconcile()
        assertEquals(listOf(90, 75), sent.map { it.octetsPerFrame })
        assertEquals(1, clears)
        assertTrue(timers.isEmpty())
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
        queue.advance(candidates, true, { sent.add(it) }, { error("候補あり") }, {})
        assertEquals(listOf(first), sent)
        assertFalse(queue.hasNext(candidates))
        assertFalse(queue.finishIfExhausted(emptyList()))
        timers.removeAt(0).run()
        assertFalse(queue.hasNext(listOf(first)))
        assertTrue(queue.hasNext(listOf(second.copy(priority = LeAudioPolicy.CODEC_PRIORITY_HIGHEST))))
        assertFalse(queue.finishIfExhausted(candidates))
        queue.advance(candidates, true, { sent.add(it) }, { error("候補あり") }, {})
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
            queue.advance(candidates, true, { assertEquals(candidate, it) }, { error("反映待ち") }, {})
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
            queue.advance(candidates, true, { sent.add(it) }, { clears++ }, { error("予約失敗後の再試行") })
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

    @Test fun broadcastOverridesOnlyQualityAndPreservesOriginalArguments() {
        val stock = intArrayOf(0, 1)
        val args = listOf(false, "name", byteArrayOf(1), null, stock, arrayOf(byteArrayOf(2)))
        assertNull(broadcastArgs(false, args))
        assertNull(broadcastArgs(true, args.take(4)))
        assertNull(broadcastArgs(true, args.take(4) + "unknown"))
        val updated = requireNotNull(broadcastArgs(true, args))
        assertEquals(args.size, updated.size)
        for (index in args.indices) if (index != 4) assertSame(args[index], updated[index])
        assertArrayEquals(intArrayOf(1, 1), updated[4] as IntArray)
        assertArrayEquals(intArrayOf(0, 1), stock)
        assertNull(broadcastArgs(true, updated.toList()))
    }

    @Test fun assistantCanBeEnabledWithoutUnicastAndRespectsMaster() {
        val settings = CodecSettings(leAudioAuracastHighQuality = true)
        assertTrue(settings.assistantActive)
        assertFalse(settings.leAudioActive)
        assertFalse(settings.copy(masterEnabled = false).assistantActive)
        assertTrue(CodecSettings(leAudioEnabled = true).assistantActive)
        assertFalse(CodecSettings(leAudioCodecExtension = true).assistantActive)
    }

    @Test fun broadcastCallersAreLimitedToTheirOwnersAndOptionalProfiles() {
        val service = Service::class.java
        val bass = BassService::class.java
        val create = setOf(service.getDeclaredMethod("createBroadcast"),
            service.getDeclaredMethod("createBroadcast", String::class.java))
        val connect = bass.getDeclaredMethod("connect", Any::class.java)
        assertEquals(create + connect, leAudioBroadcastCallers(service, bass).toSet())
        assertEquals(create, leAudioBroadcastCallers(service, null).toSet())
        assertEquals(listOf(connect), leAudioBroadcastCallers(null, bass))
        assertTrue(leAudioBroadcastCallers(null, null).isEmpty())
    }

    private class ObservedCodec(val octetsPerFrame: Int) {
        var reads = 0
        fun getCodecType(): Int {
            reads++
            return LeAudioPolicy.CODEC_LC3
        }
        fun getCodecPriority() = 0
        fun getSampleRate() = 128
        fun getBitsPerSample() = 1
        fun getChannelCount() = 1
        fun getFrameDuration() = 2
        fun getMinOctetsPerFrame() = 0
        fun getMaxOctetsPerFrame() = 155
    }

    @Test fun codecNotificationsReadOnlyTheChangedSideOfTheGroup() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> =
                if (name == "android.bluetooth.BluetoothLeAudioCodecConfig") ObservedCodec::class.java
                else super.loadClass(name)
        }
        val configs = LeAudioConfigs(loader)
        val current = ObservedCodec(120)
        val selectable = ObservedCodec(155)
        val first = LeAudioHooks.Group(2).withCurrent(configs, null, current)
        val second = first.withSelectable(configs, null, arrayOf(selectable))
        val third = second.withCurrent(configs, null, null)
        assertEquals(1, current.reads)
        assertEquals(1, selectable.reads)
        assertSame(first.currentOutput, second.currentOutput)
        assertSame(second.selectableOutputs, third.selectableOutputs)
        assertNull(third.currentOutput)
        assertEquals(155, third.selectableOutputs.single().octetsPerFrame)
    }

    @Test fun vendorLabelLookupToleratesMissingAccessors() {
        val config = object {
            fun getVendorCompanyId() = 10
            fun getVendorCodecId() = 2
        }
        assertEquals("aptX Lite", leAudioVendorLabel(config))
        assertNull(leAudioVendorLabel(object { fun getVendorCompanyId() = 10 }))
        assertNull(leAudioVendorLabel(Config()))
    }

    @Test fun android17ResolvesOptionalProfilesWithoutStaticProfileGetters() {
        val loader = profileLoader()
        val adapter = Android17Adapter.instance
        assertSame(adapter, loader.adapterService())
        assertSame(adapter.leAudio,
            loader.profileService("le_audio.LeAudioService", "getLeAudioService", "getLeAudioService"))
        assertSame(adapter.a2dp, loader.profileService("a2dp.A2dpService", "getA2dpService", "getA2dpService"))
        assertSame(adapter.bass, loader.profileService("bass_client.BassClientService",
            "getBassClientService", "getBassClientService", adapter))
        assertSame(adapter.headset, loader.profileService("hfp.HeadsetService", "getHeadsetService", "getHeadsetService"))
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

    @Test fun bassDiscoveryDoesNotConfirmUnicastOrAcceptOtherDevicesAndExpiredRequests() {
        val probe = PendingLeAudioProbe("target", 1_000L) {}
        val bass = listOf(LeAudioPolicy.UUID_BASS.uppercase())
        assertTrue(probe.acceptsBass("target", bass, 1_001L))
        assertFalse(probe.accepts("target", bass, 1_001L))
        assertFalse(probe.acceptsBass("other", bass, 1_001L))
        assertFalse(probe.acceptsBass("target", bass, 26_000L))
        assertFalse(probe.acceptsBass("target", listOf(LeAudioPolicy.UUID_LE_AUDIO), 1_001L))
        assertTrue(probe.accepts("target", bass + LeAudioPolicy.UUID_LE_AUDIO, 1_001L))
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
