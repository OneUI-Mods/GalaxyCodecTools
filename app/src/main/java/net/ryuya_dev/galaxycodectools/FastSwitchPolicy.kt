package net.ryuya_dev.galaxycodectools

// マスターと個別設定を同時に切り替えた際に、新旧の組み合わせで有効化しない。
internal data class SystemAudioSettings(
    val masterEnabled: Boolean = false,
    val fastSampleRateSwitch: Boolean = true,
    val keepHighQualityInVoip: Boolean = false,
    val disableBluetoothMic: Boolean = false,
) {
    val fastSwitchEnabled get() = masterEnabled && fastSampleRateSwitch
    val voipEnabled get() = masterEnabled && keepHighQualityInVoip
    val micDisabled get() = masterEnabled && disableBluetoothMic
    val routingEnabled get() = voipEnabled || micDisabled
}

/** A2DP の設定変更時に不要なミュートを抑え、再構成とミュート解除の待ち時間を短縮する。 */
internal object FastSwitchPolicy {
    const val FAST_RECONFIG_DELAY_MS = 20
    const val RECONFIG_MIN_TARGET_MS = 50
    const val RECONFIG_MAX_TARGET_MS = 150
    const val FAST_UNMUTE_DELAY_MS = 20
    const val DEFAULT_MSG_L_BLUETOOTH_DEVICE_CONFIG_CHANGE = 11
    const val DEFAULT_MSG_CHECK_MUTE_MUSIC = 35
    const val PENDING_UNMUTE_WINDOW_MS = 100L
    const val A2DP_PROFILE_ID = 2

    fun shortenReconfigDelay(enabled: Boolean, delayMs: Int): Int =
        if (enabled && delayMs in RECONFIG_MIN_TARGET_MS..RECONFIG_MAX_TARGET_MS) FAST_RECONFIG_DELAY_MS
        else delayMs

    fun suppressConfigChangeMute(enabled: Boolean, msg: Int, expectedConfigChangeMsg: Int): Boolean =
        enabled && msg == expectedConfigChangeMsg

    fun shortenConfigChangeReturn(
        enabled: Boolean, profile: Int?, originalDelayMs: Int, hasSendHook: Boolean,
    ): Pair<Int, Boolean> {
        if (!enabled || originalDelayMs <= 0 || profile != A2DP_PROFILE_ID) return originalDelayMs to false
        // 送信を捕捉できる場合は正の値を残し、純正の解除メッセージを待つ。
        return if (hasSendHook) 1 to true else 0 to false
    }

    fun shortenUnmuteSendDelay(
        enabled: Boolean, armed: Boolean, nowUptimeMs: Long, deadlineUptimeMs: Long,
        msg: Int, expectedMsg: Int, arg1: Int, arg2: Int, obj: Any?, delayMs: Int,
    ): Pair<Int, Boolean> {
        if (!armed) return delayMs to false
        if (nowUptimeMs > deadlineUptimeMs) return delayMs to true
        if (msg != expectedMsg || arg1 != 0 || arg2 != 0 || obj != null) return delayMs to false
        // 設定が途中で無効になっても、対象メッセージを受けた時点で待機を終える。
        return if (enabled && delayMs > FAST_UNMUTE_DELAY_MS) FAST_UNMUTE_DELAY_MS to true else delayMs to true
    }
}
