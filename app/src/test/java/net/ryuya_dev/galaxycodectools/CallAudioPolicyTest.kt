package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CallAudioPolicyTest {
    private val appUid = 10123

    @Test fun microphoneOptOutBlocksScoOnlyForRecordingAndAppCalls() {
        with(CallAudioPolicy) {
            for (keep in listOf(true, false)) for (disableMic in listOf(true, false)) {
                for (mode in -1..6) {
                    val expected = (mode == MODE_IN_COMMUNICATION && (keep || disableMic)) ||
                        (mode == MODE_NORMAL && disableMic)
                    assertEquals(expected, shouldBlockBluetoothSco(keep, disableMic, mode))
                    assertEquals(mode == MODE_IN_COMMUNICATION && (keep || disableMic),
                        shouldUseA2dpDefaultCommunicationDevice(keep || disableMic, mode, appUid, false))
                }
            }
        }
    }

    @Test fun systemCallersAndSystemOwnedCommunicationNeverLoseSco() {
        with(CallAudioPolicy) {
            for (keep in listOf(true, false)) for (disableMic in listOf(true, false)) {
                for (mode in 0..6) for (owner in listOf(UID_SYSTEM, appUid)) {
                    for (caller in listOf(1000, 1001, 1002)) {
                        assertFalse(shouldBlockBluetoothSco(keep, disableMic, mode, owner, caller))
                    }
                    val expected = (mode == MODE_NORMAL && disableMic) ||
                        (mode == MODE_IN_COMMUNICATION && owner == appUid && (keep || disableMic))
                    assertEquals(expected, shouldBlockBluetoothSco(keep, disableMic, mode, owner, appUid))
                }
            }
        }
    }

    @Test fun recordingPresetsRespectTheSelectedScopeAndExternalMicrophones() {
        with(CallAudioPolicy) {
            assertEquals(listOf(7), VOIP_CAPTURE_PRESETS)
            assertEquals(listOf(1, 5, 6, 7, 9, 10), ALL_CAPTURE_PRESETS)
            for (keep in listOf(true, false)) for (disableMic in listOf(true, false)) {
                for (mode in 0..6) for (uid in listOf(UID_SYSTEM, appUid)) {
                    fun scope(type: Int? = null, bt: Boolean = true, wired: Boolean = false) =
                        builtinMicScope(keep, disableMic, mode, uid, type, bt, wired)
                    val expected = when {
                        mode in listOf(1, 2, 4, 5, 6) || (mode == 3 && uid == UID_SYSTEM) -> BuiltinMicScope.NONE
                        disableMic -> BuiltinMicScope.ALL_RECORDING
                        keep && mode == MODE_IN_COMMUNICATION && uid == appUid -> BuiltinMicScope.VOIP_ONLY
                        else -> BuiltinMicScope.NONE
                    }
                    assertEquals(expected, scope())
                    assertEquals(BuiltinMicScope.NONE, scope(bt = false))
                    assertEquals(BuiltinMicScope.NONE, scope(wired = true))
                    for (type in listOf(3, 11, 12, 22)) assertEquals(BuiltinMicScope.NONE, scope(type))
                }
            }
        }
    }

    @Test fun onlyActiveAppCommunicationCanChangeRouting() {
        with(CallAudioPolicy) {
            for (mode in listOf(MODE_NORMAL, MODE_RINGTONE, MODE_IN_CALL, MODE_IN_COMMUNICATION, -1, 4)) {
                for (enabled in listOf(false, true)) {
                    val voip = enabled && mode == 3
                    assertEquals(voip, shouldBlockVoipSco(enabled, mode))
                    for (uid in listOf(appUid, UID_SYSTEM)) {
                        val appCall = voip && uid != 1000
                        assertEquals(appCall, shouldUseA2dpDefaultCommunicationDevice(enabled, mode, uid, false))
                        assertFalse(shouldUseA2dpDefaultCommunicationDevice(enabled, mode, uid, true))
                        assertFalse(shouldUseA2dpDefaultCommunicationDevice(enabled, mode, uid, false,
                            hasWiredOrUsbOutput = true))
                        assertEquals(appCall, shouldForceBuiltinMicForVoip(enabled, mode, uid, null, true))
                        assertFalse(shouldForceBuiltinMicForVoip(enabled, mode, uid, null, false))
                    }
                }
            }
        }
    }

    @Test fun redirectsOnlyScoForEnabledAppCommunication() {
        val flags = listOf(false, true)
        for (enabled in flags) for (mode in -2..6) for (uid in listOf(1000, appUid)) {
            val appCall = enabled && mode == 3 && uid == appUid
            for (requested in flags) for (type in listOf(null, 7, 2, 1, 3, 8, 11, 12, 22, 26)) {
                val expected = when (type) {
                    7 -> appCall
                    null -> appCall && requested
                    else -> false
                }
                assertEquals("有効=$enabled モード=$mode UID=$uid 機器=$type SCO要求=$requested", expected,
                    CallAudioPolicy.shouldRedirectScoCommunicationDevice(enabled, mode, uid, type, requested))
            }
        }
    }

    @Test fun explicitNonBluetoothRoutesKeepTheirMicrophones() {
        with(CallAudioPolicy) {
            for (type in listOf(DEVICE_TYPE_WIRED_HEADSET, DEVICE_TYPE_USB_HEADSET, DEVICE_TYPE_SPEAKER,
                DEVICE_TYPE_EARPIECE)) {
                assertFalse(shouldForceBuiltinMicForVoip(true, MODE_IN_COMMUNICATION, appUid, type, true))
            }
            for (type in listOf(null, 7, 8, 26)) {
                assertTrue(shouldForceBuiltinMicForVoip(true, MODE_IN_COMMUNICATION, appUid, type, true))
            }
        }
    }

    @Test fun internalOutputTypesSeparateA2dpBleAndWiredOrUsbDevices() {
        assertEquals(setOf(0x4, 0x8, 0x2000, 0x4000, 0x4000000), CallAudioPolicy.wiredOrUsbOutputs)
        assertEquals(setOf(0x80, 0x100, 0x200), CallAudioPolicy.a2dpOutputs)
        assertEquals(setOf(0x20000000, 0x20000001, 0x20000004), CallAudioPolicy.bleOutputs)
        assertEquals(setOf(0x80, 0x100, 0x200, 0x20000000, 0x20000001, 0x20000004), CallAudioPolicy.bluetoothOutputs)
    }
}
