package net.ryuya_dev.galaxycodectools

// 端末識別子は受け取らず、未取得と無効を区別する。
internal data class ProfileDiagnostics(
    val a2dpActive: Boolean? = null,
    val a2dpConnected: Int? = null,
    val multipointCount: Int? = null,
    val dualPlay: Boolean? = null,
    val keepDual: Int? = null,
    val offloadMode: Boolean? = null,
    val multiSound: Boolean? = null,
    val audioSharing: Boolean? = null,
    val spatialLegacyHal: Boolean? = null,
    val leAudioEnabled: Boolean? = null,
    val dualModeAudio: Boolean? = null,
    val leConnected: Int? = null,
    val leActive: Boolean? = null,
    val sameDeviceLe: Boolean? = null,
    val leBroadcast: Boolean? = null,
    val compatLevel: Int? = null,
) {
    fun blockReasons() = buildList {
        if (leActive == true && a2dpActive == false) add("le_audio_active")
        if (sameDeviceLe == true) add("same_device_le_connected")
        if (dualPlay == true) add("dual_play_active")
        if ((keepDual ?: 0) > 0) add("keep_dual_playing")
        if (multiSound == true) add("multi_sound_on")
        if (audioSharing == true) add("audio_sharing_on")
        if (spatialLegacyHal == true) add("spatial_legacy_hal")
        if (offloadMode == false && a2dpActive != false) add("offload_disabled")
        if ((multipointCount ?: 0) >= 2) add("multipoint_peer")
        if ((a2dpConnected ?: 0) >= 2) add("multipoint_a2dp_links")
        if ((compatLevel ?: 0) > 0) add("compat_level=$compatLevel")
    }

    fun format() = buildString {
        fun field(key: String, value: Any?) { append(key).append('=').append(value ?: "?").append(';') }
        field("a2dpActive", a2dpActive)
        field("a2dpConnected", a2dpConnected)
        field("multipointCount", multipointCount)
        field("dualPlay", dualPlay)
        field("keepDual", keepDual)
        field("offloadMode", offloadMode)
        field("multiSound", multiSound)
        field("audioSharing", audioSharing)
        field("spatialLegacyHal", spatialLegacyHal)
        field("leAudioEnabled", leAudioEnabled)
        field("dualModeAudio", dualModeAudio)
        field("leConnected", leConnected)
        field("leActive", leActive)
        field("sameDeviceLe", sameDeviceLe)
        field("leBroadcast", leBroadcast)
        field("compatLevel", compatLevel)
        field("blockReasons", blockReasons().joinToString(",").ifEmpty { "none" })
    }
}
