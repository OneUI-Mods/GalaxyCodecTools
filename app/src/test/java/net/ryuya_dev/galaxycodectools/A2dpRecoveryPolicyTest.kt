package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothDevice
import net.ryuya_dev.galaxycodectools.A2dpRecoveryPolicy.Trigger
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class A2dpRecoveryPolicyTest {
    private val sbc = 0x1f000000
    private val offload = 0x200000

    @Test fun requestedCodecWinsEvenWhenTheActiveDeviceUsesAdaptive() {
        val standby = BluetoothDevice("B")
        var fallbackCount = 0
        fun active(): Int {
            fallbackCount++
            return 5
        }
        val index = resolveDeviceCodecIndex(standby, { if (it === standby) 10 else null }, ::active)
        assertEquals(10, index)
        assertEquals(0, fallbackCount)
        val settings = CodecSettings(unlockAptxAdaptive = true)
        assertFalse(CodecPolicy.isOffloadSupportedNextCodec(settings, true, 0, false, false, index))
        assertTrue(CodecPolicy.checkHqCodecState(settings, true, false, index))
        assertEquals(5, resolveDeviceCodecIndex(null, { 10 }, ::active))
        assertEquals(5, resolveDeviceCodecIndex(standby, { null }, ::active))
        assertEquals(5, resolveDeviceCodecIndex(standby, { error("照会失敗") }, ::active))
        assertEquals(3, fallbackCount)
    }

    @Test fun reconnectCancellationIsScopedToItsDevice() {
        val active = BluetoothDevice("A")
        val task = LhdcReconnect(active) {}
        assertFalse(task.matches(BluetoothDevice("B")))
        assertTrue(task.matches(active))
        assertTrue(task.matches(null))
    }

    @Test fun disconnectOnlyResetsNegotiationForTheActiveOrLastDevice() {
        val active = BluetoothDevice("A")
        val standby = BluetoothDevice("B")
        assertFalse(shouldResetNegotiation(standby, active, listOf(active, standby)))
        assertFalse(shouldResetNegotiation(standby, active, emptyList<BluetoothDevice>()))
        assertFalse(shouldResetNegotiation(standby, null, listOf(active)))
        assertFalse(shouldResetNegotiation(standby, null, null))
        assertTrue(shouldResetNegotiation(active, active, listOf(standby)))
        assertTrue(shouldResetNegotiation(standby, null, listOf(standby)))
        assertTrue(shouldResetNegotiation(standby, null, emptyList<BluetoothDevice>()))
        assertTrue(shouldResetNegotiation(null, active, listOf(active)))
    }

    @Test fun blockedRequestsDoNotInvalidateAcceptedOrInFlightPreferences() {
        val order = PreferenceOrder()
        val active = order.reserve()
        assertTrue(order.accept(active, null))
        val next = order.reserve()
        for (reason in listOf("dual_play", "not_selectable", "ldac_disabled", "uhq_disabled", "no_device")) {
            assertFalse(order.accept(order.reserve(), reason))
            assertEquals(active, order.generation)
        }
        assertTrue(order.accept(next, null))
        val slow = order.reserve()
        assertTrue(order.accept(order.reserve(), null))
        assertFalse(order.accept(slow, null))
        val beforeDisconnect = order.reserve()
        order.invalidate()
        assertFalse(order.accept(beforeDisconnect, null))
    }

    @Test fun advanceSwitchDoesNotTakeOverCallOrExistingSuspension() {
        assertTrue(canSuspendA2dp(0, "A2dpSuspended=false"))
        assertTrue(canSuspendA2dp(0, "other=true;A2dpSuspended=0"))
        assertFalse(canSuspendA2dp(0, null))
        for (value in listOf("A2dpSuspended=true", "true", "A2dpSuspended=1", "other=0;A2dpSuspended = TRUE;")) {
            assertFalse(canSuspendA2dp(0, value))
        }
        for (mode in listOf(1, 2, 3, 4, 5, 6)) assertFalse(canSuspendA2dp(mode, "A2dpSuspended=false"))
    }

    @Test fun optionalCodecSyncRestoresDepthAfterReentryAndExceptionsOnTheCallingThreadOnly() {
        val sync = OptionalCodecSync()
        assertFalse(sync.active)
        assertThrows(IllegalStateException::class.java) {
            sync.intercept {
                assertTrue(sync.active)
                assertTrue(sync.intercept { sync.active })
                assertTrue(sync.active)
                var otherActive = true
                Thread { otherActive = sync.active }.apply { start() }.join()
                assertFalse(otherActive)
                error("自動同期に失敗")
            }
        }
        assertFalse(sync.active)
    }

    @Test fun onlyHighestSbcPriorityProtectsTheSelectedDeviceDuringAutomaticSync() {
        val guard = ExplicitSbcGuard<String>()
        guard.onCodecPreference("first", 0, 8501)
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("first", true))
        guard.onCodecPreference("first", 0, 1_000_000)
        assertTrue(guard.shouldSuppressEnableOptionalCodecs("first", true))
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("second", true))
        guard.onCodecPreference("first", 0, 8501)
        assertTrue(guard.shouldSuppressEnableOptionalCodecs("first", true))
    }

    @Test fun manualHdAudioAndOtherCodecSelectionsReleaseOnlyTheirOwnDevice() {
        val guard = ExplicitSbcGuard<String>()
        guard.onCodecPreference("first", 0, 1_000_000)
        guard.onCodecPreference("second", 0, 1_000_000)
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("first", false))
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("first", true))
        assertTrue(guard.shouldSuppressEnableOptionalCodecs("second", true))
        guard.onCodecPreference("second", 5, 1_000_000)
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("second", true))
    }

    @Test fun disconnectionAndBluetoothShutdownDoNotCarrySbcSelectionAcrossConnections() {
        val guard = ExplicitSbcGuard<String>()
        guard.onCodecPreference("first", 0, 1_000_000)
        guard.onCodecPreference("second", 0, 1_000_000)
        guard.onDeviceDisconnected("first")
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("first", true))
        assertTrue(guard.shouldSuppressEnableOptionalCodecs("second", true))
        guard.onCodecPreference("first", 0, 1_000_000)
        guard.clear()
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("first", true))
        assertFalse(guard.shouldSuppressEnableOptionalCodecs("second", true))
    }

    @Test fun initialFormatOnlyReplacesUnknownAdaptiveOnAnOffloadEnabledA2dpOutput() {
        fun initial(profile: Int = 2, format: Int = 0, codec: Int? = 5,
                    supported: Boolean = true, disabled: Boolean = false) =
            A2dpRecoveryPolicy.resolveInitialA2dpOffloadFormat(profile, format, codec, supported, disabled)

        assertEquals(offload, initial())
        for (profile in listOf(-1, 0, 1, 11, 21, 22, 26)) assertNull(initial(profile = profile))
        for (format in listOf(-1, sbc, offload, 0x4000000)) assertNull(initial(format = format))
        for (codec in listOf(null, -1, 0, 1, 2, 3, 4, 6, 7, 8, 9, 10, 2048)) assertNull(initial(codec = codec))
        assertNull(initial(supported = false))
        assertNull(initial(disabled = true))
        assertNull(initial(supported = false, disabled = true))
    }

    private fun resolve(
        trigger: Trigger, profile: Int = 2, output: Int = 0x80, state: Int = 2, connected: Boolean = false,
        scheduled: Boolean = false, codec: Int = sbc, offloadEnabled: Int = 1, initialOffloadFormat: Int? = null,
    ) = A2dpRecoveryPolicy.resolveCodec(trigger, profile, output, state, connected, scheduled, codec,
        offloadEnabled, initialOffloadFormat)

    @Test fun confirmedInitialOffloadRecoversBothPathsBeforeTheOffloadNotification() {
        for (trigger in Trigger.entries) {
            for (codec in listOf(0, sbc)) {
                assertEquals(offload, resolve(trigger, codec = codec, offloadEnabled = 0, initialOffloadFormat = offload))
            }
            assertNull(resolve(trigger, connected = true, offloadEnabled = 0, initialOffloadFormat = offload))
            assertNull(resolve(trigger, scheduled = true, offloadEnabled = 0, initialOffloadFormat = offload))
        }
        assertEquals(offload, resolve(Trigger.CONFIG_CHANGE, codec = sbc, offloadEnabled = 1, initialOffloadFormat = offload))
        assertNull(resolve(Trigger.AVAILABILITY, offloadEnabled = 0, initialOffloadFormat = sbc))
        assertNull(resolve(Trigger.CONFIG_CHANGE, codec = 0, offloadEnabled = 0, initialOffloadFormat = sbc))
    }

    @Test fun configEventNumbersAndInvalidFormatsAreIgnored() {
        for (raw in listOf(Int.MIN_VALUE, -1, 0, 1, 5, 2048, 0x00ffffff))
            assertEquals(0, A2dpRecoveryPolicy.configChangeFormat(raw))
        for (raw in listOf(offload, sbc, 0x04000000))
            assertEquals(raw, A2dpRecoveryPolicy.configChangeFormat(raw))
    }

    @Test fun extendedIdIsRequiredWhenAdaptiveAndLc3ShareAnIndex() {
        val adaptive = SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE
        assertEquals(true, A2dpRecoveryPolicy.isAdaptiveCodec(5, 34, null))
        for (sdk in listOf(35, 36, 37)) {
            assertEquals(true, A2dpRecoveryPolicy.isAdaptiveCodec(5, sdk, adaptive))
            assertEquals(false, A2dpRecoveryPolicy.isAdaptiveCodec(5, sdk, null))
            assertEquals(false, A2dpRecoveryPolicy.isAdaptiveCodec(5, sdk, 6L))
            assertEquals(false, A2dpRecoveryPolicy.isAdaptiveCodec(4, sdk, adaptive))
        }
    }

    @Test fun availabilityNeverRetriesTheSameOffloadFormat() {
        for (enabled in listOf(0, 1)) {
            assertNull(resolve(Trigger.AVAILABILITY, codec = offload, offloadEnabled = enabled,
                initialOffloadFormat = offload))
        }
    }

    @Test fun configChangePrefersReportedCodecAndOnlySubstitutesConfirmedOffload() {
        for (enabled in listOf(-1, 0, 1, 2)) {
            for (codec in listOf(sbc, offload, 0x4000000)) {
                assertEquals(codec, resolve(Trigger.CONFIG_CHANGE, codec = codec, offloadEnabled = enabled))
            }
            assertEquals(if (enabled == 1) offload else null,
                resolve(Trigger.CONFIG_CHANGE, codec = 0, offloadEnabled = enabled))
        }
    }

    @Test fun failedAvailabilityRetriesOnlyWithNewlyEnabledOffload() {
        for (codec in listOf(sbc, 0, 0x4000000)) {
            assertEquals(offload, resolve(Trigger.AVAILABILITY, codec = codec))
            for (enabled in listOf(-1, 0, 2)) {
                assertNull(resolve(Trigger.AVAILABILITY, codec = codec, offloadEnabled = enabled))
            }
        }
        assertNull(resolve(Trigger.AVAILABILITY, codec = offload))
    }

    @Test fun bothPathsRequireAnUnregisteredConnectedA2dpOutputWithoutPendingSwitch() {
        for (trigger in Trigger.entries) {
            for (state in listOf(-1, 0, 1, 3, 4)) {
                for (codec in listOf(0, sbc, offload)) assertNull(resolve(trigger, state = state, codec = codec))
            }
            for (profile in listOf(0, 1, 11, 21, 22, 26)) assertNull(resolve(trigger, profile = profile))
            for (output in listOf(0, 8, 0x100, 0x200, 0x20000000)) assertNull(resolve(trigger, output = output))
            assertNull(resolve(trigger, connected = true))
            assertNull(resolve(trigger, scheduled = true))
        }
    }

    @Test fun nestedCallsDelegateOnceAndNeverStartAnotherRecovery() {
        val guard = A2dpRecoveryGuard()
        var originalCalls = 0
        var retries = 0
        fun nested() = guard.intercept({ ++originalCalls }) { retries++ }
        val result = guard.intercept({ nested() }) {
            retries++
            nested()
            error("再登録失敗")
        }
        assertEquals(1, result)
        assertEquals(2, originalCalls)
        assertEquals(1, retries)
        assertEquals(3, nested())
        assertEquals(2, retries)
    }

    @Test fun initialOffloadCounterIsOmittedUntilUsedAndFitsAlongsideRecoveryAndMicrophoneDiagnostics() {
        val baseline = formatSystemAudioState("installed", 1, 2, 3, a2dpRecover = 4)
        assertTrue(baseline.endsWith(";a2dpRecover=4"))
        assertEquals("$baseline;btCodecOffload=5",
            formatSystemAudioState("installed", 1, 2, 3, a2dpRecover = 4, btCodecOffloadHits = 5))
        val max = Long.MAX_VALUE
        val state = formatSystemAudioState("installed", max, max, max, max, max, max,
            btMicOff = true, micPresets = "0,1,5,6,7,9,10", a2dpRecover = max, btCodecOffloadHits = max)
        assertTrue(state.endsWith(";a2dpRecover=$max;btCodecOffload=$max"))
        assertTrue(state.length <= SYSTEM_AUDIO_STATE_LIMIT)
        assertEquals(state, Snapshot(pid = 1, systemState = state).forStorage(Snapshot(pid = 1)).systemState)
    }
}
