package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothProfile
import android.content.ContextWrapper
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
    @Test fun externalGameDisableRespectsTheManualGroupUntilAnotherGroupIsSelected() {
        assertTrue(suppressLeAudioGameDisable(true, false, 7, 8))
        assertTrue(suppressLeAudioGameDisable(false, true, null, 8))
        assertTrue(suppressLeAudioGameDisable(false, true, 7, null))
        assertTrue(suppressLeAudioGameDisable(false, true, 7, 7))
        assertFalse(suppressLeAudioGameDisable(false, true, 7, 8))
        assertFalse(suppressLeAudioGameDisable(false, false, 7, 7))
        assertFalse(suppressLeAudioGameDisable(false, null, null, null))
    }

    @Test fun manualOffAndLongFramesAllowExternalDisableEvenInLowLatencyMode() {
        for ((manual, selected) in listOf(7 to 7, 7 to null, null to 7)) {
            assertFalse(suppressLeAudioGameDisable(true, false, manual, selected))
            assertFalse(suppressLeAudioGameDisable(true, null, manual, selected, LeAudioPolicy.FRAME_10000))
            assertFalse(suppressLeAudioGameDisable(true, true, manual, selected, LeAudioPolicy.FRAME_10000))
            assertTrue(suppressLeAudioGameDisable(true, null, manual, selected, LeAudioPolicy.FRAME_7500))
        }
        assertTrue(suppressLeAudioGameDisable(true, false, 7, 8, LeAudioPolicy.FRAME_10000))
    }

    @Test fun vcpMuteRequiresBothMuteStatesToBeKnownAndClear() {
        assertTrue(canMuteLeAudioGroup(false, false))
        for (muted in listOf(true, null)) {
            assertFalse(canMuteLeAudioGroup(muted, false))
            assertFalse(canMuteLeAudioGroup(false, muted))
        }
    }

    @Test fun ownVcpMuteIsReleasedUnlessSystemMuteIsConfirmedOrServiceIsMissing() {
        assertTrue(shouldUnmuteLeAudioGroup(true, false))
        assertTrue(shouldUnmuteLeAudioGroup(true, null))
        assertFalse(shouldUnmuteLeAudioGroup(true, true))
        for (systemMuted in listOf(false, true, null))
            assertFalse(shouldUnmuteLeAudioGroup(false, systemMuted))
    }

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

    @Test fun inputChangesRunOnTheServiceQueueOrWithItsMonitorHeld() {
        val service = InputService()
        val loader = profileLoader()
        val tasks = mutableListOf<Runnable>()
        val previous = service.mActiveAudioInDevice
        dispatchLeAudioInput(service, post = { tasks.add(it) }) {
            unregisterLeAudioInput(loader, service) { true }
        }
        assertSame(previous, service.mActiveAudioInDevice)
        tasks.single().run()
        assertNull(service.mActiveAudioInDevice)
        dispatchLeAudioInput(service) {
            assertTrue(Thread.holdsLock(service))
            registerLeAudioInput(loader, service) { true }
        }
        assertSame(service.mActiveAudioOutDevice, service.mActiveAudioInDevice)
        assertThrows(IllegalStateException::class.java) {
            dispatchLeAudioInput(service, post = { false }) { throw AssertionError("停止中のハンドラを迂回しました") }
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

    private class ClassicProfile {
        val policies = mutableMapOf<BluetoothDevice, Int>()
        val connects = mutableListOf<BluetoothDevice>()
        var state = BluetoothProfile.STATE_DISCONNECTED
        fun getConnectionState(device: BluetoothDevice) = state
        fun getConnectionPolicy(device: BluetoothDevice) = policies[device] ?: LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN
        fun setConnectionPolicy(device: BluetoothDevice, policy: Int): Boolean {
            policies[device] = policy
            return true
        }
        fun connect(device: BluetoothDevice) = connects.add(device)
    }

    private class ToggleAdapter {
        val uuids = mutableMapOf<BluetoothDevice, List<String>>()
        val a2dp = ClassicProfile()
        val headset = ClassicProfile()
        var lookups = 0
        fun getRemoteUuids(device: BluetoothDevice) = uuids[device]
        fun getA2dpService() = Optional.of(a2dp).also { lookups++ }
        fun getHeadsetService() = Optional.of(headset).also { lookups++ }
    }

    private class ToggleService(val group: Int = 7) {
        val adapterService = ToggleAdapter()
        val dualUuids = listOf(LeAudioPolicy.UUID_LE_AUDIO, LeAudioPolicy.UUID_A2DP_SINK, LeAudioPolicy.UUID_HFP)
        val left = BluetoothDevice("00:00:00:00:00:01")
        val right = BluetoothDevice("00:00:00:00:00:02")
        val other = BluetoothDevice("00:00:00:00:00:03")
        var active = listOf(null, left)
        var connected = listOf(other, right, BluetoothDevice(left.address), BluetoothDevice(right.address))
        private val currentPolicies = mutableMapOf(left to LeAudioPolicy.CONNECTION_POLICY_ALLOWED)
        val policies = mutableListOf<Pair<BluetoothDevice, Int>>()
        val connects = mutableListOf<BluetoothDevice>()
        val disconnects = mutableListOf<BluetoothDevice>()
        var rejectPolicy: BluetoothDevice? = null
        var rejectDisconnect: BluetoothDevice? = null
        val activations = mutableListOf<BluetoothDevice>()

        fun getActiveDevices() = active
        fun setActiveDevice(device: BluetoothDevice) = activations.add(device)
        fun getConnectedDevices() = connected
        fun getGroupId(device: BluetoothDevice) = when (device.address) {
            other.address -> 8
            left.address, right.address -> group
            else -> -1
        }
        fun getConnectionPolicy(device: BluetoothDevice) =
            currentPolicies[device] ?: LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN
        fun setConnectionPolicy(device: BluetoothDevice, policy: Int): Boolean {
            policies.add(device to policy)
            if (device === rejectPolicy) return false
            currentPolicies[device] = policy
            return true
        }
        fun connect(device: BluetoothDevice) = connects.add(device)
        fun disconnect(device: BluetoothDevice): Boolean {
            disconnects.add(device)
            return device !== rejectDisconnect
        }
    }

    private val toggleTimers = mutableListOf<Runnable>()
    private fun toggleHooks() = LeAudioHooks(ContextWrapper(null), profileLoader(), enqueue = Runnable::run,
        postDelayed = { task, delay ->
            assertEquals(400L, delay)
            toggleTimers.add(task)
        }, removeCallbacks = { toggleTimers.remove(it) }, liveChanged = {}, publish = {})

    @Test fun disablingLeAudioForbidsAndDisconnectsBothEarsOnceWithoutAffectingOtherGroups() = with(ToggleService()) {
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, other))
        assertEquals(listOf(left, right).map { it to LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN }, policies)
        assertEquals(listOf(left, right), disconnects)
        assertTrue(connects.isEmpty())
    }

    @Test fun explicitToggleNeverFallsBackToTheActiveGroup() = with(ToggleService()) {
        val hooks = toggleHooks()
        assertEquals("no_device", hooks.setDeviceLeAudioEnabled(this, false, null, explicitTarget = true))
        val classic = BluetoothDevice("00:00:00:00:00:04")
        assertEquals("unsupported", hooks.setDeviceLeAudioEnabled(this, false, classic, explicitTarget = true))
        assertTrue(policies.isEmpty())
        assertTrue(disconnects.isEmpty())
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, false, other, explicitTarget = true))
        assertEquals(listOf(other to LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN), policies)
        assertEquals(listOf(other), disconnects)
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, true, other, explicitTarget = true))
        assertEquals(listOf(other, other), policies.map { it.first })
        assertTrue(connects.isEmpty())
        adapterService.uuids[classic] = dualUuids
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, true, classic, explicitTarget = true))
        assertEquals(classic to LeAudioPolicy.CONNECTION_POLICY_ALLOWED, policies.last())
        assertEquals(listOf(other), disconnects)
    }

    @Test fun explicitToggleOfOneEarChangesOnlyItsOwnGroup() = with(ToggleService()) {
        active = listOf(other)
        connected = listOf(other, left, right, BluetoothDevice(left.address))
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, right, explicitTarget = true))
        assertEquals(listOf(left, right), disconnects)
        assertEquals(listOf(left, right), policies.map { it.first })
    }

    @Test fun disablingLeAudioRestoresOnlyTheClassicProfilesAdvertisedByEachEar() = with(ToggleService()) {
        adapterService.uuids[left] = dualUuids
        adapterService.uuids[right] = listOf(LeAudioPolicy.UUID_LE_AUDIO, LeAudioPolicy.UUID_HFP)
        adapterService.uuids[other] = dualUuids
        val allowed = LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        val forbidden = LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN
        assertEquals(forbidden, adapterService.a2dp.getConnectionPolicy(left))
        assertEquals(forbidden, adapterService.headset.getConnectionPolicy(left))

        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, other))
        assertEquals(listOf(left to forbidden, right to forbidden), policies)
        assertEquals(listOf(left, right), disconnects)
        assertEquals(mapOf(left to allowed), adapterService.a2dp.policies)
        assertEquals(mapOf(left to allowed, right to allowed), adapterService.headset.policies)
        assertTrue(adapterService.a2dp.connects.isEmpty())
        assertTrue(adapterService.headset.connects.isEmpty())
        assertEquals(1, toggleTimers.size)
        toggleTimers.removeAt(0).run()
        assertEquals(listOf(left), adapterService.a2dp.connects)
        assertTrue(adapterService.headset.connects.isEmpty())
        assertTrue(toggleTimers.isEmpty())
    }

    @Test fun disablingLeOnlyAudioNeverLooksUpOrChangesClassicProfiles() = with(ToggleService()) {
        for (device in listOf(left, right)) adapterService.uuids[device] = listOf(LeAudioPolicy.UUID_LE_AUDIO)
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, null))
        assertEquals(listOf(left, right), disconnects)
        assertEquals(0, adapterService.lookups)
        assertTrue(toggleTimers.isEmpty())
        assertTrue(adapterService.a2dp.policies.isEmpty())
        assertTrue(adapterService.headset.policies.isEmpty())
        assertTrue(adapterService.a2dp.connects.isEmpty())
        assertTrue(adapterService.headset.connects.isEmpty())
    }

    @Test fun disablingLeAudioReconnectsOnlyDisconnectedAllowedProfiles() = with(ToggleService()) {
        adapterService.uuids[left] = dualUuids
        adapterService.a2dp.policies[left] = LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        adapterService.headset.policies[left] = LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        adapterService.headset.state = BluetoothProfile.STATE_CONNECTED
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, null))
        assertEquals(listOf(left), adapterService.a2dp.connects)
        assertTrue(adapterService.headset.connects.isEmpty())
        adapterService.a2dp.state = BluetoothProfile.STATE_CONNECTING
        toggleTimers.single().run()
        assertEquals(listOf(left), adapterService.a2dp.connects)
    }

    @Test fun delayedA2dpRetryRespectsNewerProfilePolicies() = with(ToggleService()) {
        adapterService.uuids[left] = dualUuids
        adapterService.uuids[right] = dualUuids
        val hooks = toggleHooks()
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, false, null))
        assertEquals(2, toggleTimers.size)
        setConnectionPolicy(left, LeAudioPolicy.CONNECTION_POLICY_ALLOWED)
        adapterService.a2dp.policies[right] = LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN
        toggleTimers.forEach(Runnable::run)
        assertTrue(adapterService.a2dp.connects.isEmpty())
    }

    @Test fun disablingLeAudioLeavesConnectedA2dpAloneWithoutSchedulingARetry() = with(ToggleService()) {
        adapterService.uuids[left] = listOf(LeAudioPolicy.UUID_LE_AUDIO, LeAudioPolicy.UUID_A2DP_SINK)
        adapterService.a2dp.policies[left] = LeAudioPolicy.CONNECTION_POLICY_ALLOWED
        adapterService.a2dp.state = BluetoothProfile.STATE_CONNECTED
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, null))
        assertTrue(adapterService.a2dp.connects.isEmpty())
        assertTrue(adapterService.headset.policies.isEmpty())
        assertTrue(toggleTimers.isEmpty())
    }

    @Test fun disablingLeAudioRequiresAllPoliciesOrAllDisconnectsToSucceed() = with(ToggleService()) {
        val hooks = toggleHooks()
        rejectPolicy = left
        rejectDisconnect = right
        assertEquals("failed", hooks.setDeviceLeAudioEnabled(this, false, null))
        assertEquals(listOf(left, right), policies.map { it.first })
        assertEquals(listOf(left, right), disconnects)
        rejectDisconnect = null
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, false, null))
        rejectPolicy = null
        rejectDisconnect = left
        assertEquals("", hooks.setDeviceLeAudioEnabled(this, false, null))
    }

    @Test fun enablingLeAudioChecksEachPolicyEvenAfterTheFirstSuccess() = with(ToggleService()) {
        adapterService.uuids[left] = dualUuids
        active = listOf(null, left, right)
        connected = listOf(left, other)
        rejectPolicy = right
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, true, null))
        assertEquals(listOf(left), connects)
        assertEquals(listOf(right to LeAudioPolicy.CONNECTION_POLICY_ALLOWED), policies)
        assertTrue(disconnects.isEmpty())
        assertEquals(0, adapterService.lookups)
    }

    @Test fun unknownGroupDoesNotCombineUnrelatedConnectedDevices() = with(ToggleService(group = -1)) {
        active = emptyList()
        connected = listOf(left, right)
        assertEquals("", toggleHooks().setDeviceLeAudioEnabled(this, false, null))
        assertEquals(listOf(left to LeAudioPolicy.CONNECTION_POLICY_FORBIDDEN), policies)
        assertEquals(listOf(left), disconnects)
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

    // 実機と同じ反射経路で要求値を読み戻せるよう、設定とビルダーを兼ねる。
    class ManualCodec {
        var codecType = 0
        var codecPriority = 0
        var sampleRate = 0
        var bitsPerSample = 0
        var channelCount = 0
        var frameDuration = 0
        var octetsPerFrame = 0
        var minOctetsPerFrame = 0
        var maxOctetsPerFrame = 0
        fun build() = this
    }

    private class ManualSession(mode: LeAudioMode = LeAudioMode.LOW_LATENCY, gameSupported: Boolean = true) {
        private val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String) = when (name) {
                "android.bluetooth.BluetoothLeAudioCodecConfig",
                "android.bluetooth.BluetoothLeAudioCodecConfig\$Builder" -> ManualCodec::class.java
                else -> super.loadClass(name)
            }
        }
        private val configs = LeAudioConfigs(loader)
        val mService = ToggleService()
        val timers = mutableListOf<Runnable>()
        val hooks = LeAudioHooks(ContextWrapper(null), loader, enqueue = Runnable::run,
            postDelayed = { task, _ -> timers.add(task) }, removeCallbacks = { timers.remove(it) },
            liveChanged = {}, publish = {})
        val base = CodecSettings(leAudioEnabled = true, leAudioMode = mode)
        val manual = with(LeAudioPolicy) {
            LeAudioCodecSpec(CODEC_LC3, CODEC_PRIORITY_HIGHEST, SAMPLE_RATE_48000, BITS_PER_SAMPLE_16,
                CHANNEL_COUNT_1, FRAME_10000, 120)
        }
        val short = manual.copy(frameDuration = LeAudioPolicy.FRAME_7500, octetsPerFrame = 90)
        val voice = manual.copy(sampleRate = LeAudioPolicy.SAMPLE_RATE_16000, octetsPerFrame = 40)
        val games = mutableListOf<Boolean>()
        var failGame = false
        data class Request(val group: Int, val input: LeAudioCodecSpec, val output: LeAudioCodecSpec, val game: Boolean)
        val sent = mutableListOf<Request>()
        var accept = true
        @Suppress("UNCHECKED_CAST")
        val groups = hooks.profileField("groups") as MutableMap<Int, LeAudioHooks.Group>

        init {
            // 初期化済みのネイティブと両グループの能力だけを用意し、以降は実際の通知経路を通す。
            val codecs = listOf(manual.copy(octetsPerFrame = 0), short.copy(octetsPerFrame = 0),
                short.copy(sampleRate = LeAudioPolicy.SAMPLE_RATE_32000, octetsPerFrame = 60), voice)
            hooks.groupStreamStatusChanged(this, mService.group, streaming = true)
            if (gameSupported) {
                hooks.javaClass.getDeclaredField("gameMethod").apply { isAccessible = true }
                    .set(hooks, javaClass.profileMethod("setInGame", java.lang.Boolean.TYPE))
            }
            for (id in listOf(7, 8)) {
                groups[id] = LeAudioHooks.Group(id, selectableInputs = codecs, selectableOutputs = codecs)
            }
            hooks.apply(base)
        }

        fun setInGame(enabled: Boolean) {
            check((hooks.profileField("ownGameCall") as ThreadLocal<*>).get() == true)
            check(!failGame)
            games.add(enabled)
        }

        fun setCodecConfigPreference(id: Int, input: ManualCodec, output: ManualCodec): Boolean {
            sent.add(Request(id, requireNotNull(configs.read(input)), requireNotNull(configs.read(output)),
                games.lastOrNull() == true))
            return accept
        }

        fun request(spec: LeAudioCodecSpec?, expectedReason: String = if (accept) "" else "failed") {
            var result: Pair<Boolean, String>? = null
            hooks.requestManualOutput(spec) { success, reason -> result = success to reason }
            assertEquals(expectedReason.isEmpty() to expectedReason, result)
        }

        fun requestGame(enabled: Boolean, expectedReason: String = "") {
            var result: Pair<Boolean, String>? = null
            hooks.requestManualGameMode(enabled) { success, reason -> result = success to reason }
            assertEquals(expectedReason.isEmpty() to expectedReason, result)
        }

        fun assertOverride(expected: LeAudioCodecSpec?, gameMode: Boolean? = null) {
            assertEquals(expected, hooks.profileField("manualOutput"))
            assertEquals(gameMode, hooks.profileField("manualGameMode"))
            val group = if (expected != null || gameMode != null) mService.group else null
            assertEquals(group, hooks.profileField("manualGroupId"))
        }
    }

    @Test fun inactiveGroupKeepsItsOwnCachedCodecsAndBothEars() = with(ManualSession(LeAudioMode.AUTO)) {
        val id = mService.group
        groups[id] = groups.getValue(id).copy(currentOutput = manual, currentInput = voice)
        groups[8] = groups.getValue(8).copy(currentOutput = short)
        hooks.activeDeviceChanged(true)
        val playing = hooks.liveSnapshots().single { it.active }
        assertSame(mService.left, playing.device)
        assertEquals(listOf(mService.left, mService.right), playing.memberDevices)
        mService.active = emptyList()
        hooks.activeDeviceChanged(false)
        assertNull(hooks.profileField("selected"))
        val snapshots = hooks.liveSnapshots()
        assertEquals(2, snapshots.size)
        assertTrue(snapshots.none { it.active })
        val idle = snapshots.single { it.groupId == id }
        assertTrue(idle.connected)
        assertSame(mService.right, idle.device)
        assertEquals(playing.key, idle.key)
        assertEquals(manual, idle.currentOutput)
        assertEquals(voice, idle.currentInput)
        assertEquals(groups.getValue(id).selectableOutputs, idle.selectableOutputs)
        assertEquals(short, snapshots.single { it.groupId == 8 }.currentOutput)
        assertEquals(idle, hooks.snapshotForDevice(mService.left))
        mService.active = listOf(mService.other)
        hooks.activeDeviceChanged(true)
        assertEquals(manual, hooks.snapshotForDevice(mService.right).currentOutput)
        assertEquals(short, hooks.liveSnapshot(null).currentOutput)
    }

    @Test fun unknownLeGroupsDeduplicateOnlyByAddressAndNeverUseAddressesAsLabels() =
        with(ManualSession(LeAudioMode.AUTO)) {
            val first = BluetoothDevice("00:00:00:00:00:AB", alias = "00:00:00:00:00:ab")
            val second = BluetoothDevice("00:00:00:00:00:CD")
            mService.active = listOf(null, first)
            mService.connected = listOf(second, BluetoothDevice(first.address.lowercase()), second)
            val snapshots = hooks.liveSnapshots()
            assertEquals(listOf(first, second), snapshots.map { it.device })
            assertTrue(snapshots.all { it.groupId == -1 && it.currentOutput == null })
            val state = collectLiveAudioState(1L, null, null, hooks) { error("A2DP は未接続です") }
            assertEquals(listOf(true, false), state.devices.map { it.leAudioActive })
            assertEquals(listOf("", ""), state.devices.map { it.label })
            assertEquals("", hooks.setDeviceLeAudioEnabled(mService, false, second, explicitTarget = true))
            assertEquals(listOf(second), mService.disconnects)
        }

    @Test fun targetedManualOutputRejectsStandbyAndChangedGroupsEvenForAuto() = with(ManualSession(LeAudioMode.AUTO)) {
        fun request(groupId: Int, output: LeAudioCodecSpec?): Pair<Boolean, String>? {
            var result: Pair<Boolean, String>? = null
            hooks.requestManualOutput(output, groupId) { success, reason -> result = success to reason }
            return result
        }
        assertEquals(false to "no_device", request(8, manual))
        assertEquals(false to "no_device", request(8, null))
        mService.active = listOf(mService.other)
        assertEquals(false to "no_device", request(mService.group, manual))
        assertTrue(sent.isEmpty())
        hooks.activeDeviceChanged(true)
        assertEquals(true to "", request(8, manual))
        assertEquals(8, sent.single().group)
    }

    private class MusicService(val connected: List<BluetoothDevice>) {
        fun getConnectedDevices() = connected
    }

    @Test fun activeClassicAndStandbyLeAudioNeverShareStateOrCommands() = with(ManualSession(LeAudioMode.AUTO)) {
        val buds = BluetoothDevice("00:00:00:00:00:AB", name = "Galaxy Buds2")
        val earphones = BluetoothDevice(mService.right.address, alias = "EarFun Air Pro 4")
        val service = MusicService(listOf(BluetoothDevice(buds.address.lowercase())))
        groups[mService.group] = groups.getValue(mService.group).copy(currentOutput = manual, currentInput = voice)
        mService.active = emptyList()
        mService.connected = listOf(earphones)
        hooks.activeDeviceChanged(false)
        val codec = A2dpCodecEntry(0, "SBC")
        val state = collectLiveAudioState(1L, service, buds, hooks) {
            assertSame(buds, it)
            codec to listOf(codec)
        }
        assertEquals(listOf(buds.name, earphones.alias), state.devices.map { it.label })
        val first = state.devices.first()
        assertTrue(first.a2dpActive)
        assertEquals(codec, first.a2dpCurrent)
        assertFalse(first.leAudioDeviceSupported || first.leAudioDeviceEnabled || first.leAudioConnected)
        assertNull(first.leAudioCurrentOut)
        assertFalse(state.leAudioConnected || state.leAudioDeviceEnabled || state.leAudioDeviceSupported)
        assertEquals(-1, state.leAudioGroupId)
        val second = state.devices.last()
        assertFalse(second.isActive || second.a2dpConnected)
        assertTrue(second.useLeAudio && second.leAudioDeviceEnabled && second.leAudioDeviceSupported)
        assertEquals(manual, second.leAudioCurrentOut)
        val classic = connectedA2dpDevices(service, buds)
        assertEquals(listOf(buds), classic)
        val connected = hooks.liveSnapshots()
        assertEquals(LiveAudioTarget(buds, false), resolveAudioTarget(first.key, classic, connected))
        assertNull(resolveAudioTarget(second.key, classic))
        assertNull(resolveAudioTarget("absent", classic, connected))
        val target = requireNotNull(resolveAudioTarget(second.key, classic, connected))
        assertTrue(target.useLeAudio)
        var result: Pair<Boolean, String>? = null
        hooks.activateDevice(target.device) { ok, reason -> result = ok to reason }
        assertEquals(true to "", result)
        assertEquals(listOf(earphones), mService.activations)
    }

    @Test fun bothClassicEarsMergeIntoTheirSharedLeGroupAndPreferTheActiveEar() = with(ManualSession(LeAudioMode.AUTO)) {
        val service = MusicService(listOf(mService.left, mService.right))
        val state = collectLiveAudioState(1L, service, mService.right, hooks) {
            assertSame(mService.right, it)
            null to emptyList()
        }
        assertEquals(2, state.devices.size)
        val merged = state.devices.first()
        assertTrue(merged.leAudioActive && merged.a2dpActive && merged.useLeAudio)
        assertEquals(mService.right.address, merged.key)
        assertEquals(mService.group, merged.leAudioGroupId)
        assertEquals("", merged.label)
        assertEquals(8, state.devices.last().leAudioGroupId)
        assertEquals(LiveAudioTarget(mService.right, true),
            resolveAudioTarget(merged.key, service.connected, hooks.liveSnapshots()))
    }

    @Test fun multipleClassicDevicesKeepTheirOwnCodecAndPolicyAndSortByActivityThenLabel() =
        with(ManualSession(LeAudioMode.AUTO)) {
            mService.active = emptyList()
            mService.connected = emptyList()
            hooks.activeDeviceChanged(false)
            val first = BluetoothDevice("01", name = "Zulu")
            val second = BluetoothDevice("02", name = "beta")
            val third = BluetoothDevice("03", name = "Alpha")
            mService.adapterService.uuids[second] = mService.dualUuids
            mService.setConnectionPolicy(second, LeAudioPolicy.CONNECTION_POLICY_ALLOWED)
            val service = MusicService(listOf(second, third, BluetoothDevice(second.address)))
            val state = collectLiveAudioState(1L, service, first, hooks) {
                A2dpCodecEntry(it.address.toInt(), "AAC") to emptyList()
            }
            assertEquals(listOf("Zulu", "Alpha", "beta"), state.devices.map { it.label })
            assertEquals(listOf(1, 3, 2), state.devices.map { it.a2dpCurrent?.index })
            assertEquals(listOf(false, false, true), state.devices.map { it.leAudioDeviceEnabled })
            assertEquals(listOf(false, false, true), state.devices.map { it.leAudioDeviceSupported })
            val idle = collectLiveAudioState(2L, null, null, hooks) { error("A2DP は未接続です") }
            assertTrue(idle.devices.isEmpty())
            assertTrue(idle.leAudioServiceAvailable && idle.leAudioGameModeAvailable)
        }

    @Test fun liveSnapshotOmitsInvalidCodecsOnlyForUnusedDirections() = with(ManualSession(LeAudioMode.AUTO)) {
        val group = groups.getValue(mService.group)
        val invalid = LeAudioCodecSpec(LeAudioPolicy.CODEC_INVALID)
        groups[group.id] = group.copy(currentInput = invalid, currentOutput = manual)
        hooks.activeDeviceChanged(true)
        val playback = hooks.liveSnapshot(null)
        assertEquals(manual, playback.currentOutput)
        assertNull(playback.currentInput)
        assertTrue(";in=Invalid" in hooks.stateSummary())

        groups[group.id] = group.copy(currentInput = voice, currentOutput = invalid)
        hooks.activeDeviceChanged(true)
        val recording = hooks.liveSnapshot(null)
        assertEquals(voice, recording.currentInput)
        assertNull(recording.currentOutput)
    }

    @Test fun suppressedExternalDisableTransfersGameOwnershipUntilAutomaticOrManualRelease() {
        for (mode in listOf(LeAudioMode.LOW_LATENCY, LeAudioMode.AUTO)) with(ManualSession(mode)) {
            if (mode == LeAudioMode.AUTO) requestGame(true)
            val forwarded = mutableListOf<Boolean>()
            hooks.interceptGameChange(this, true) { forwarded.add(true) }
            assertEquals(true, hooks.reloadState()[1])
            assertEquals(false, hooks.reloadState()[2])
            hooks.interceptGameChange(this, false) { forwarded.add(false) }
            assertEquals(listOf(true), forwarded)
            assertEquals(true, hooks.reloadState()[1])
            assertEquals(true, hooks.reloadState()[2])
            assertEquals(listOf(true), games)

            if (mode == LeAudioMode.AUTO) request(null) else hooks.apply(base.copy(leAudioMode = LeAudioMode.AUTO))
            hooks.activeDeviceChanged(true)
            assertEquals(listOf(true, false), games)
            assertEquals(false, hooks.reloadState()[1])
            assertEquals(false, hooks.reloadState()[2])
        }
    }

    @Test fun tenMsSelectionReplacesManualGameOnlyWhenAccepted() = with(ManualSession()) {
        requestGame(true)
        accept = false
        request(manual)
        assertOverride(null, true)
        requestGame(true)
        accept = true
        request(manual)
        assertOverride(manual, false)
        assertEquals("forwarded", hooks.interceptGameChange(this, false) { "forwarded" })
        assertFalse(hooks.liveSnapshot(null).inGame)
    }

    @Test fun manualGameModeSurvivesReconciliationAndTemporaryInactivityUntilAuto() {
        for (mode in LeAudioMode.entries) with(ManualSession(mode)) {
            val automatic = mode == LeAudioMode.LOW_LATENCY
            val initial = hooks.liveSnapshot(null)
            assertTrue(initial.gameModeAvailable)
            assertEquals(automatic, initial.inGame)
            val enabled = !automatic
            val expected = games + enabled
            requestGame(enabled)
            assertEquals(expected, games)
            assertEquals(enabled, hooks.liveSnapshot(null).inGame)
            hooks.activeDeviceChanged(true)

            // 片耳だけが残り、アクティブなグループを一時的に取得できない。
            mService.active = emptyList()
            hooks.activeDeviceChanged(false)
            mService.connected = listOf(mService.right)
            hooks.connectionChanged()
            hooks.activeDeviceChanged(true)
            sent.clear()
            mService.active = listOf(mService.right)
            hooks.activeDeviceChanged(true)
            assertOverride(null, enabled)
            assertEquals(expected, games)
            // ゲームモードだけの手動指定ではコーデックの自動選択を止めない。
            assertEquals(mode != LeAudioMode.AUTO, sent.isNotEmpty())

            request(null)
            assertOverride(null)
            assertEquals(expected + automatic, games)
            assertEquals(automatic, hooks.liveSnapshot(null).inGame)
        }
    }

    @Test fun gameModeSetWhileInactiveFollowsTheNextGroupUnlessDisconnected() {
        for (disconnect in listOf(true, false)) with(ManualSession(LeAudioMode.AUTO)) {
            mService.active = emptyList()
            hooks.activeDeviceChanged(false)
            requestGame(true)
            assertNull(hooks.profileField("manualGroupId"))
            if (disconnect) {
                mService.connected = emptyList()
                hooks.connectionChanged()
                assertOverride(null)
            }
            mService.connected = listOf(mService.left)
            mService.active = listOf(mService.left)
            hooks.activeDeviceChanged(true)
            if (disconnect) {
                assertOverride(null)
                assertEquals(listOf(true, false), games)
            } else {
                assertOverride(null, true)
                assertEquals(listOf(true), games)
            }
        }
    }

    @Test fun manualGameModeEndsOnLastDisconnectOrGroupChange() {
        for (disconnect in listOf(true, false)) with(ManualSession()) {
            requestGame(false)
            hooks.activeDeviceChanged(false)
            assertOverride(null, false)
            if (disconnect) {
                mService.connected = listOf(mService.other)
                hooks.connectionChanged()
                assertOverride(null)
                mService.connected = listOf(mService.left)
            } else {
                mService.active = listOf(mService.other)
            }
            hooks.activeDeviceChanged(true)
            assertOverride(null)
            assertEquals(listOf(true, false, true), games)
        }
    }

    @Test fun failedGameChangesAndRejectedAutoKeepTheLastSuccessfulChoice() = with(ManualSession()) {
        requestGame(false)
        failGame = true
        requestGame(true, "failed")
        assertFalse(hooks.liveSnapshot(null).inGame)
        assertNull((hooks.profileField("ownGameCall") as ThreadLocal<*>).get())
        failGame = false
        accept = false
        request(null)
        hooks.activeDeviceChanged(true)
        assertOverride(null, false)
        assertEquals(listOf(true, false), games)
    }

    @Test fun missingGameMethodOrNativeInterfaceIsUnsupported() {
        with(ManualSession(gameSupported = false)) {
            assertFalse(hooks.liveSnapshot(null).gameModeAvailable)
            requestGame(true, "unsupported")
            assertTrue(games.isEmpty())
            assertOverride(null)
        }
        with(ManualSession(LeAudioMode.AUTO)) {
            hooks.bluetoothOff()
            requestGame(true, "unsupported")
            assertTrue(games.isEmpty())
            assertOverride(null)
        }
    }

    @Test fun manual16kIsRejectedBeforeSendingWhen48kIsAvailable() = with(ManualSession()) {
        val pending = timers.single()
        sent.clear()
        request(voice, "not_selectable")
        assertTrue(sent.isEmpty())
        assertOverride(null)
        assertEquals(listOf(true), games)
        assertSame(pending, timers.single())
    }

    @Test fun manual48kTenMsSurvivesCisReconfigurationWithoutGameOrAutomaticRetries() = with(ManualSession()) {
        val stale = timers.single()
        assertEquals(short, sent.single().output)
        sent.clear()
        request(manual)
        assertEquals(listOf(true, false), games)
        assertEquals(false, hooks.reloadState()[1])
        assertEquals(false, hooks.reloadState()[2])
        assertEquals(ManualSession.Request(7, manual, manual, false), sent.single())
        assertTrue(timers.isEmpty())

        mService.active = emptyList()
        hooks.activeDeviceChanged(false)
        mService.connected = listOf(mService.other, mService.right)
        hooks.connectionChanged()
        assertOverride(manual, false)
        // アクティブなグループをまだ取得できない時点でもゲームモードを戻さない。
        hooks.activeDeviceChanged(true)
        mService.active = listOf(mService.right)
        hooks.activeDeviceChanged(true)
        stale.run()
        hooks.groupStreamStatusChanged(this, 7, streaming = true)
        assertOverride(manual, false)
        assertEquals(7, hooks.reloadState()[3])
        assertEquals(listOf(true, false), games)
        assertEquals(listOf(manual), sent.map { it.output })
        assertTrue(timers.isEmpty())
    }

    @Test fun manualOutputEndsWhenItsLastDeviceDisconnectsEvenIfAnotherGroupRemains() {
        for (keepOther in listOf(false, true)) with(ManualSession()) {
            request(manual)
            hooks.activeDeviceChanged(false)
            assertOverride(manual, false)
            mService.connected = if (keepOther) listOf(mService.other) else emptyList()
            hooks.connectionChanged()
            assertOverride(null)
            mService.connected = listOf(mService.left)
            hooks.activeDeviceChanged(true)
            assertEquals(90, sent.last().output.octetsPerFrame)
            assertTrue(sent.last().game)
        }
    }

    @Test fun anotherActiveGroupReleasesManualOutputEvenAfterAnInactiveInterval() = with(ManualSession()) {
        request(manual)
        hooks.activeDeviceChanged(false)
        mService.active = listOf(mService.other)
        hooks.activeDeviceChanged(true)
        assertOverride(null)
        assertEquals(8, sent.last().group)
        assertEquals(90, sent.last().output.octetsPerFrame)
        assertTrue(sent.last().game)
    }

    @Test fun autoClearsTheManualPreferenceThenRestoresTheConfiguredMode() {
        for (mode in listOf(LeAudioMode.LOW_LATENCY, LeAudioMode.HIGH_QUALITY)) with(ManualSession(mode)) {
            val original = sent.single()
            val lowLatency = mode == LeAudioMode.LOW_LATENCY
            assertEquals(if (lowLatency) 90 else 155, original.output.octetsPerFrame)
            assertEquals(lowLatency, original.game)
            request(manual)
            sent.clear()
            request(null)
            assertOverride(null)
            val clear = LeAudioPolicy.clearPreferenceSpec(manual)
            assertEquals(listOf(ManualSession.Request(7, clear, clear, false), original), sent)
            assertEquals(1, timers.size)
        }
    }

    @Test fun standardModeOnlyClearsTheManualPreferenceOnExplicitAuto() = with(ManualSession(LeAudioMode.AUTO)) {
        request(manual)
        hooks.activeDeviceChanged(false)
        hooks.activeDeviceChanged(true)
        hooks.groupStreamStatusChanged(this, 7, streaming = true)
        assertOverride(manual)
        assertEquals(manual, sent.single().output)
        request(null)
        assertOverride(null)
        assertEquals(listOf(manual, LeAudioPolicy.clearPreferenceSpec(manual)), sent.map { it.output })
        assertTrue(games.isEmpty())
        assertTrue(timers.isEmpty())
    }

    @Test fun bluetoothOffNativeReplacementAndRetirementDiscardTheManualGroup() {
        for (endSession in listOf<LeAudioHooks.() -> Unit>(
            { bluetoothOff() }, { groupStreamStatusChanged(Any(), 7, streaming = false) }, { retire() },
        )) with(ManualSession()) {
            request(manual)
            requestGame(false)
            hooks.endSession()
            assertOverride(null)
        }
    }

    @Test fun rejectedChangesKeepThePreviousOverrideAndShortFramesKeepGameMode() = with(ManualSession()) {
        request(short)
        assertEquals(listOf(true), games)
        assertOverride(short)
        accept = false
        request(manual)
        assertOverride(short)
        request(null)
        assertOverride(short)
        assertTrue(timers.isEmpty())
    }

    @Test fun manualOutputSurvivesUnrelatedSettingsUntilLeAudioPolicyChanges() = with(ManualSession(LeAudioMode.AUTO)) {
        request(manual)
        requestGame(true)
        for (next in listOf(base.copy(sbcXqMode = SbcXqMode.AUTO), base.copy(unlockAptxHd = false),
            base.copy(keepHighQualityInVoip = true), base.copy(disableBluetoothMic = true))) {
            hooks.apply(next)
            assertOverride(manual, true)
        }
        for (next in listOf(base.copy(leAudioEnabled = false), base.copy(leAudioMode = LeAudioMode.HIGH_QUALITY),
            base.copy(leAudioUnlockOpus = true))) {
            hooks.apply(base)
            request(manual)
            requestGame(true)
            hooks.apply(next)
            assertOverride(null)
        }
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
