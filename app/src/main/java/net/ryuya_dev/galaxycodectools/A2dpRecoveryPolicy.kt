package net.ryuya_dev.galaxycodectools

import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothProfile

/** 接続中に明示選択された SBC だけを、優先度変更に伴う自動同期から保護する。 */
internal class ExplicitSbcGuard<D : Any> {
    private val devices = mutableSetOf<D>()

    @Synchronized fun onCodecPreference(device: D, codecIndex: Int, priority: Int) {
        if (codecIndex != 0) devices.remove(device)
        else if (priority == BluetoothCodecConfig.CODEC_PRIORITY_HIGHEST) devices.add(device)
    }

    @Synchronized fun shouldSuppressEnableOptionalCodecs(device: D, inOptionalCodecSync: Boolean): Boolean {
        if (inOptionalCodecSync) return device in devices
        // OS の HD オーディオ設定などからの明示操作を優先する。
        devices.remove(device)
        return false
    }

    @Synchronized fun onDeviceDisconnected(device: D?) {
        if (device == null) devices.clear() else devices.remove(device)
    }

    @Synchronized fun clear() = devices.clear()
}

/** A2DP 出力の初回登録で形式を補い、登録に失敗した場合は再試行の可否を判定する。 */
internal object A2dpRecoveryPolicy {
    const val A2DP_PROFILE = BluetoothProfile.A2DP
    const val CODEC_TYPE_APTX_ADAPTIVE = 5
    const val OFFLOAD_CODEC_FORMAT = 0x200000
    enum class Trigger { CONFIG_CHANGE, AVAILABILITY }

    // @Fexture69 さんの指摘に感謝。番号 5 は拡張型を持つ世代では LC3 と衝突する。
    fun isAdaptiveCodec(codecType: Int, sdk: Int, extendedId: Long?): Boolean =
        codecType == CODEC_TYPE_APTX_ADAPTIVE &&
            (sdk < 35 || extendedId == SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE)

    // 構成変更の第 2 引数がイベント番号の場合は、音声形式として渡さない。
    fun configChangeFormat(rawCodec: Int): Int = when {
        rawCodec == OFFLOAD_CODEC_FORMAT -> rawCodec
        rawCodec <= 0 || (rawCodec and 0xFF000000.toInt()) == 0 -> 0
        else -> rawCodec
    }

    fun resolveInitialA2dpOffloadFormat(
        profile: Int, stockFormat: Int, codecType: Int?, offloadSupported: Boolean, offloadDisabled: Boolean,
    ): Int? = OFFLOAD_CODEC_FORMAT.takeIf {
        profile == A2DP_PROFILE && stockFormat == 0 && codecType == CODEC_TYPE_APTX_ADAPTIVE &&
            offloadSupported && !offloadDisabled
    }

    fun isConnectedOutput(profile: Int, audioSystemDevice: Int, state: Int): Boolean =
        profile == A2DP_PROFILE && audioSystemDevice == CallAudioPolicy.INTERNAL_OUT_BLUETOOTH_A2DP &&
            state == BluetoothProfile.STATE_CONNECTED

    fun resolveCodec(
        trigger: Trigger, profile: Int, audioSystemDevice: Int, state: Int, connected: Boolean,
        hasScheduled: Boolean, codec: Int, offloadEnabled: Int, initialOffloadFormat: Int? = null,
    ): Int? {
        if (!isConnectedOutput(profile, audioSystemDevice, state) || connected || hasScheduled) return null
        // 再起動後はオフロードの有効化通知より先に aptX Adaptive を確認できることがある。
        val initialOffload = initialOffloadFormat == OFFLOAD_CODEC_FORMAT
        return when (trigger) {
            Trigger.AVAILABILITY -> OFFLOAD_CODEC_FORMAT.takeIf {
                codec != OFFLOAD_CODEC_FORMAT && (offloadEnabled == 1 || initialOffload)
            }
            Trigger.CONFIG_CHANGE -> when {
                initialOffload -> OFFLOAD_CODEC_FORMAT
                codec != 0 -> codec
                offloadEnabled == 1 -> OFFLOAD_CODEC_FORMAT
                else -> null
            }
        }
    }
}
