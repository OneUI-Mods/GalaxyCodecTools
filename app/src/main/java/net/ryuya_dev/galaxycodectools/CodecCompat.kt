package net.ryuya_dev.galaxycodectools

import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecType
import android.os.Build
import androidx.annotation.RequiresApi
import dev.ryuya.xposedkit.HotReloadGate
import java.lang.reflect.Method

@Suppress("DEPRECATION")
internal object CodecCompat {
    fun option(config: BluetoothCodecConfig, adaptive: Boolean, aptxLl: Boolean = false): Pair<Long, String>? {
        val index = index(config)
        if (aptxLl && index == 10) return SettingsCodecListPolicy.legacyOption(10)
        if (!aptxLl && (config.codecType == 10 || index == 10)) return null
        if (adaptive && index == 5) return SettingsCodecListPolicy.legacyOption(5)
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.option(config)?.let { return it }
        if (config.codecType == 5) return null
        // 設定アプリではネイティブ探索結果を参照できない。旧世代の番号 7 は SSC。
        val type = if (Build.VERSION.SDK_INT < 37 && config.codecType == 7) 8 else config.codecType
        return SettingsCodecListPolicy.legacyOption(type)
    }

    fun index(config: BluetoothCodecConfig, lhdcv5Supported: Boolean = Build.VERSION.SDK_INT >= 37): Int =
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.extendedIndex(config, lhdcv5Supported) ?: config.codecType
        else config.codecType

    fun setType(
        builder: BluetoothCodecConfig.Builder, index: Int, source: BluetoothCodecConfig?,
        settings: CodecSettings,
    ) {
        if (Build.VERSION.SDK_INT >= 35 && index == 10) {
            CodecApi35.setAptxLlType(builder)
        } else if (Build.VERSION.SDK_INT >= 35 && source != null &&
            CodecApi35.matchesSource(source, index, settings)) {
            CodecApi35.copyExtended(builder, source)
        } else if (Build.VERSION.SDK_INT >= 35 && index == 5 && CodecPolicy.unlock(settings, index)) {
            CodecApi35.setAdaptiveType(builder)
        } else builder.setCodecType(index)
    }

    fun supported(a2dp: BluetoothA2dp) =
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.supported(a2dp) else emptyList()

    fun types(value: Any?, lhdcv5Supported: Boolean) =
        if (Build.VERSION.SDK_INT >= 35) CodecApi35.types(value, lhdcv5Supported) else ""
}

// Android 14 でのクラス検証時に拡張型を解決させない。公開境界にも拡張型を含めない。
@RequiresApi(35)
internal object CodecApi35 {
    private const val LHDC_ID = 327307049727L
    private val adaptiveType by lazy { createType(5, SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE, "AptX-Adaptive") }
    private val aptxLlType by lazy { createType(10, SettingsCodecListPolicy.CODEC_ID_APTX_LL, "AptX-LL") }

    fun aptxLlCodecType(): BluetoothCodecType? = aptxLlType

    fun adaptiveCodecType(): BluetoothCodecType? = adaptiveType

    // 設定プロセスでも共用するため、呼び出し時はキャッシュ済みのフラグだけを参照する。
    fun installAdaptiveFactories(
        module: HookEntry, resolver: A2dpSymbols, prefix: String, ids: MutableSet<String>,
        onError: (String, Throwable) -> Unit, aptxLlEnabled: () -> Boolean = { false },
        hookedMethods: MutableSet<Method>? = null, reloadGate: HotReloadGate? = null, enabled: () -> Boolean,
    ): Boolean {
        var installed = false
        fun register(method: Method?, adaptiveKey: Any, llKey: Any) {
            if (method == null) return
            val id = "$prefix.BluetoothCodecType.${method.name}"
            runCatching {
                module.hook(method).setId(id).intercept { chain ->
                    fun active(): Any? {
                        val original = chain.proceed()
                        val key = chain.args[0]
                        return when {
                            original != null -> original
                            key == llKey && aptxLlEnabled() -> aptxLlCodecType()
                            key == adaptiveKey && enabled() -> adaptiveCodecType()
                            else -> null
                        }
                    }
                    if (reloadGate == null) active() else reloadGate.invoke(chain) { active() }
                }
                hookedMethods?.add(method)
                ids.add(id)
                installed = true
            }.onFailure { onError(id, it) }
        }
        register(resolver.codecTypeCreateFromType(), 5, 10)
        register(resolver.codecTypeCreateFromId(), SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE,
            SettingsCodecListPolicy.CODEC_ID_APTX_LL)
        return installed
    }

    // Android 15 以降では番号 5 と 10 だけから追加コーデックの拡張型を復元できない。
    // 優先度・オフロード設定でコピー元がない場合は、実機の公開コンストラクタで生成する。
    private fun createType(index: Int, id: Long, name: String): BluetoothCodecType? = runCatching {
        BluetoothCodecType::class.java.getConstructor(
            Int::class.javaPrimitiveType, Long::class.javaPrimitiveType, String::class.java,
        ).newInstance(index, id, name)
    }.getOrNull()

    @Suppress("DEPRECATION")
    fun setAdaptiveType(builder: BluetoothCodecConfig.Builder) {
        val type = adaptiveType
        if (type != null) builder.setExtendedCodecType(type) else builder.setCodecType(BluetoothCodecConfig.SOURCE_CODEC_TYPE_LC3)
    }

    @Suppress("DEPRECATION")
    @SuppressLint("WrongConstant")
    fun setAptxLlType(builder: BluetoothCodecConfig.Builder) {
        val type = aptxLlType
        if (type != null) builder.setExtendedCodecType(type) else builder.setCodecType(10)
    }

    fun extendedIndex(config: BluetoothCodecConfig, lhdcv5Supported: Boolean) =
        config.extendedCodecType?.let { type ->
            when (SettingsCodecListPolicy.comparisonId(type.codecId)) {
                SettingsCodecListPolicy.CODEC_ID_SONY_LDAC -> 4
                LHDC_ID -> if (lhdcv5Supported) 7 else null
                SettingsCodecListPolicy.CODEC_ID_APTX_ADAPTIVE -> 5
                SettingsCodecListPolicy.CODEC_ID_APTX_LL -> 10
                else -> samsungIndex(type, lhdcv5Supported)
            }
        }

    private fun samsungIndex(type: BluetoothCodecType, lhdcv5Supported: Boolean): Int? {
        val index = SettingsCodecListPolicy.codecIndex(type.codecId, type.codecName)
        if (index != 8 && index != 9) return null
        return if (lhdcv5Supported) index else index - 1
    }

    fun matchesSource(config: BluetoothCodecConfig, index: Int, settings: CodecSettings): Boolean {
        if (config.extendedCodecType == null) return false
        // Adaptive を解放していない場合、番号 5 は LC3 などの純正の拡張型を引き継ぐ。
        if (index == 3 || index == 6 || (index == 5 && !CodecPolicy.unlock(settings, index))) {
            return CodecCompat.index(config, settings.lhdcv5Supported) == index
        }
        return extendedIndex(config, settings.lhdcv5Supported) == index
    }

    fun copyExtended(builder: BluetoothCodecConfig.Builder, config: BluetoothCodecConfig) {
        builder.setExtendedCodecType(requireNotNull(config.extendedCodecType))
    }

    fun option(config: BluetoothCodecConfig) = config.extendedCodecType?.let { it.codecId to it.codecName }

    @SuppressLint("MissingPermission")
    fun supported(a2dp: BluetoothA2dp) = a2dp.supportedCodecTypes.map { it.codecId to it.codecName }

    fun types(value: Any?, lhdcv5Supported: Boolean) = (value as? Collection<*>)?.filterIsInstance<BluetoothCodecType>()
        ?.joinToString(",") { type ->
            val index = samsungIndex(type, lhdcv5Supported)
                ?: SettingsCodecListPolicy.codecIndex(type.codecId, type.codecName)
            "$index=${type.codecName.replace(',', ' ')}"
        }.orEmpty()
}
