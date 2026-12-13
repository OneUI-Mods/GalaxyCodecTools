package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import android.os.Build
import androidx.annotation.RequiresApi

@Suppress("DEPRECATION")
internal object CodecCompat {
    fun option(config: BluetoothCodecConfig): Pair<Long, String>? {
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.option(config)?.let { return it }
        return SettingsCodecListPolicy.legacyOption(config.codecType)
    }

    fun index(config: BluetoothCodecConfig): Int =
        if (Build.VERSION.SDK_INT >= 35 && CodecApi35.isLhdc(config)) 7 else config.codecType

    fun setType(builder: BluetoothCodecConfig.Builder, index: Int, source: BluetoothCodecConfig?) {
        if (Build.VERSION.SDK_INT >= 35 && index == 7 && source != null && CodecApi35.isLhdc(source)) {
            CodecApi35.copyLhdc(builder, source)
        } else builder.setCodecType(index)
    }

    fun supported(a2dp: BluetoothA2dp) =
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.supported(a2dp) else emptyList()

    fun types(value: Any?) =
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.types(value) else ""
}

// Android 14 でのクラス検証時に拡張型を解決させない。公開境界にも拡張型を含めない。
@RequiresApi(35)
internal object CodecApi35 {
    private const val LHDC_ID = 327307049727L

    fun isLhdc(config: BluetoothCodecConfig) = config.extendedCodecType?.codecId == LHDC_ID

    fun copyLhdc(builder: BluetoothCodecConfig.Builder, config: BluetoothCodecConfig) {
        builder.setExtendedCodecType(requireNotNull(config.extendedCodecType))
    }

    fun option(config: BluetoothCodecConfig) = config.extendedCodecType?.let { it.codecId to it.codecName }

    @SuppressLint("MissingPermission")
    fun supported(a2dp: BluetoothA2dp) = a2dp.supportedCodecTypes.map { it.codecId to it.codecName }

    fun types(value: Any?) = (value as? Collection<*>)?.filterIsInstance<BluetoothCodecType>()
        ?.joinToString(",") { type ->
            val index = SettingsCodecListPolicy.codecIndex(type.codecId, type.codecName)
            "$index=${type.codecName.replace(',', ' ')}"
        }.orEmpty()
}
