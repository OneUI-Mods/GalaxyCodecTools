package net.ryuya_dev.galaxycodectools

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ProfileDiagnosticsTest {
    @Test fun identifiesAllBlockersInStableOrder() {
        val state = ProfileDiagnostics(
            a2dpActive = false, a2dpConnected = 2, multipointCount = 2, dualPlay = true, keepDual = 1,
            offloadMode = false, multiSound = true, audioSharing = true, spatialLegacyHal = true,
            leAudioEnabled = true, dualModeAudio = true, leConnected = 1, leActive = true,
            sameDeviceLe = true, leBroadcast = false, compatLevel = 2,
        )
        val reasons = listOf("le_audio_active", "same_device_le_connected", "dual_play_active",
            "keep_dual_playing", "multi_sound_on", "audio_sharing_on", "spatial_legacy_hal",
            "multipoint_peer", "multipoint_a2dp_links", "compat_level=2")
        assertEquals(reasons, state.blockReasons())
        val text = state.format()
        assertTrue(text.endsWith("blockReasons=${reasons.joinToString(",")};"))
        assertTrue(text.contains("leAudioEnabled=true;dualModeAudio=true;leConnected=1;leActive=true;"))
        assertTrue(text.length < 1024)
    }

    @Test fun disabledOffloadIsExpectedOnlyWhenA2dpIsKnownToBeInactive() {
        val state = ProfileDiagnostics(a2dpActive = false, offloadMode = false)
        assertTrue(state.blockReasons().isEmpty())
        assertEquals(listOf("le_audio_active"), state.copy(leActive = true).blockReasons())
        assertEquals(listOf("offload_disabled"), state.copy(a2dpActive = true).blockReasons())
        assertEquals(listOf("offload_disabled"), state.copy(a2dpActive = null).blockReasons())
    }

    @Test fun unavailableAndConcurrentProfilesDoNotImplyBlocking() {
        val unknown = ProfileDiagnostics(leActive = true)
        assertTrue(unknown.blockReasons().isEmpty())
        assertTrue("a2dpActive=?;" in unknown.format())
        assertTrue("offloadMode=?;" in unknown.format())
        val concurrent = unknown.copy(a2dpActive = true, a2dpConnected = 1, multipointCount = 1,
            offloadMode = true, keepDual = 0, compatLevel = 0)
        assertTrue(concurrent.blockReasons().isEmpty())
        assertTrue("blockReasons=none;" in concurrent.format())
        assertEquals(listOf("multipoint_peer"), concurrent.copy(multipointCount = 3).blockReasons())
    }

    class LegacyService {
        fun getConnectedDevices() = listOf("非公開", "非公開")
        fun isDualPlayEnabled(): Boolean = error("この世代では利用不可")
        fun getKeepDualPlaying() = 1
    }

    class Helper(@JvmField val mAdapterService: Adapter) {
        @JvmField val mAudioSharingEnabled = true
        fun isOffloadEnabled() = false
    }

    class Adapter(private val service: LeService?) {
        fun getLeAudioService() = java.util.Optional.ofNullable(service)
    }

    class LeService {
        fun getConnectedDevices() = listOf("Ab:CD:ef:01:02:03")
        fun getActiveDevices() = listOf(null, "非公開")
        fun isBroadcastActive() = true
        companion object {
            @JvmStatic fun isEnabled() = true
        }
    }

    open class ProfileService(private val mAdapterService: Adapter)

    class InheritedService : ProfileService(Adapter(LeService()))

    class GetterService : ProfileService(Adapter(null)) {
        fun getAdapterService() = Adapter(LeService())
    }

    @Test fun adapterLookupUsesHelperThenGetterThenInheritedField() {
        fun read(service: Any, helper: Helper? = null) =
            readProfileDiagnostics(javaClass.classLoader!!, service, helper, null, Result.success(null), null)

        val connected = ProfileDiagnostics(a2dpActive = false, leConnected = 1, leActive = true, leBroadcast = true)
        assertEquals(connected, read(InheritedService()))
        assertEquals(connected, read(GetterService()))
        assertEquals(ProfileDiagnostics(a2dpActive = false, audioSharing = true, offloadMode = false),
            read(GetterService(), Helper(Adapter(null))))
    }

    @Test fun optionalSamsungApisFailIndependentlyAndNeverExposeDeviceValues() {
        val loader = object : ClassLoader(javaClass.classLoader) {
            override fun loadClass(name: String): Class<*> =
                if (name == "com.android.bluetooth.le_audio.LeAudioService") LeService::class.java
                else super.loadClass(name)
        }
        val missing = readProfileDiagnostics(loader, null, null, null, Result.failure(NoSuchMethodException()), null)
        assertEquals(ProfileDiagnostics(leAudioEnabled = true), missing)
        val empty = readProfileDiagnostics(loader, LegacyService(), Helper(Adapter(null)), null, Result.success(null), 0)
        assertEquals(ProfileDiagnostics(a2dpActive = false, a2dpConnected = 2, keepDual = 1, audioSharing = true,
            offloadMode = false, leAudioEnabled = true, compatLevel = 0), empty)
        val full = readProfileDiagnostics(loader, LegacyService(), Helper(Adapter(LeService())), null, Result.success(null), 0)
        assertEquals(empty.copy(leConnected = 1, leActive = true, leBroadcast = true), full)
        assertTrue("非公開" !in full.format() && "Ab:CD" !in full.format())
    }
}
