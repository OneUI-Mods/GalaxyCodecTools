package net.ryuya_dev.galaxycodectools

import android.os.Build
import java.lang.reflect.Method

internal enum class CompanionState {
    ACTIVE_R22, ACTIVE, APM_ONLY, NO_METAMODULE, MOUNT_FAILED, PATCH_FAILED, INACTIVE;

    val failed get() = this == NO_METAMODULE || this == MOUNT_FAILED || this == PATCH_FAILED
}
internal enum class QhsNvmState {
    ACTIVE, DISABLED, PATCH_FAILED, UNRESOLVED_NVM, NO_METAMODULE, MOUNT_FAILED, AUTO_ROLLBACK, BT_FAILED,
}

internal enum class A2dpOffloadState { SUPPORTED, DISABLED, UNSUPPORTED, UNKNOWN }

internal data class A2dpOffloadCapabilities(val state: A2dpOffloadState, val codecs: Set<String>) {
    // Adaptive は追加モジュールが提供するため、純正の一覧にはなくてもオフロード自体は必要。
    val allowsAdaptive get() = state != A2dpOffloadState.DISABLED && state != A2dpOffloadState.UNSUPPORTED

    fun supportsCodec(token: String) = state == A2dpOffloadState.SUPPORTED && token.lowercase() in codecs

    fun isPermanentlyUnsupported(token: String) = state == A2dpOffloadState.UNSUPPORTED ||
        (state == A2dpOffloadState.SUPPORTED && token.lowercase() !in codecs)

    fun isToggleAllowed(token: String) = state == A2dpOffloadState.UNKNOWN || supportsCodec(token)
}

internal fun isImmutablePropertyKey(key: String) = key.startsWith("ro.")

internal class SystemPropertyCache(
    private val keys: List<String>,
    private val reader: (String) -> String,
) {
    private val cachedImmutableProperties by lazy {
        keys.filter(::isImmutablePropertyKey).associateWith(reader)
    }

    fun properties(): Map<String, String> {
        val immutable = cachedImmutableProperties
        // 診断用のキー順を保ち、変更され得る値だけを毎回読み直す。
        return keys.associateWith { key -> immutable[key] ?: reader(key) }
    }
}

internal object SnapdragonGuard {
    const val A2DP_OFFLOAD_SUPPORTED = "ro.bluetooth.a2dp_offload.supported"
    const val A2DP_OFFLOAD_DISABLED = "persist.bluetooth.a2dp_offload.disabled"
    const val A2DP_OFFLOAD_CAP = "persist.bluetooth.a2dp_offload.cap"
    const val COMPANION = "debug.galaxycodectools.aptx_ad_hal"
    const val COMPANION_STATE = "debug.galaxycodectools.aptx_ad_hal_state"
    const val COMPANION_VERSION = "debug.galaxycodectools.aptx_ad_hal_ver"
    const val COMPANION_PROC = "debug.galaxycodectools.aptx_ad_hal_proc"
    const val SBC_XQ_HAL = "debug.galaxycodectools.sbc_xq_hal"
    const val APM_FAST_SWITCH = "debug.galaxycodectools.apm_fast_switch"
    const val APM_FAST_SWITCH_STATE = "debug.galaxycodectools.apm_fast_switch_state"
    const val APM_FAST_SWITCH_PROC = "debug.galaxycodectools.apm_fast_switch_proc"
    const val QCOM_BT_SOC = "persist.vendor.qcom.bluetooth.soc"
    const val APTX_R22 = "persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support"
    const val QHS_NVM = "debug.galaxycodectools.qhs_nvm"
    const val QHS_NVM_STATE = "debug.galaxycodectools.qhs_nvm_state"
    const val QHS_NVM_FILE = "debug.galaxycodectools.qhs_nvm_file"
    const val BT_NV_VER = "vendor.bluetooth_nv_ver"
    const val BT_SNOOP_LOG_MODE = "persist.bluetooth.btsnooplogmode"
    const val QHS_MIN_COMPANION_VERSION_CODE = 30

    private val nvmName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")
    private val missingValues = setOf("", "none", "unknown", "null", "false", "disabled", "off", "0", "n/a")
    private val bluetoothNvm = Regex(".*nvm?[0-9]*\\.(bin|b[0-9a-f]{2})", RegexOption.IGNORE_CASE)
    private val offloadSeparators = Regex("[-,\\s]+")

    fun a2dpOffloadCapabilities(props: Map<String, String>, propsReported: Boolean): A2dpOffloadCapabilities {
        // Samsung 独自の許可リストではなく、ハードウェアが広告する一覧を使う。
        val codecs = props[A2DP_OFFLOAD_CAP].orEmpty().lowercase().split(offloadSeparators)
            .filterTo(mutableSetOf()) { it.isNotBlank() }
        val disabled = props[A2DP_OFFLOAD_DISABLED].orEmpty().trim().lowercase()
        val supported = props[A2DP_OFFLOAD_SUPPORTED].orEmpty().trim().lowercase()
        val state = when {
            disabled == "true" || disabled == "1" -> A2dpOffloadState.DISABLED
            supported == "false" || supported == "0" -> A2dpOffloadState.UNSUPPORTED
            (supported == "true" || supported == "1") && codecs.isNotEmpty() -> A2dpOffloadState.SUPPORTED
            // アプリからは SELinux で空欄に見えるため、報告を受け取るまでは非対応と確定しない。
            propsReported -> A2dpOffloadState.UNSUPPORTED
            else -> A2dpOffloadState.UNKNOWN
        }
        return A2dpOffloadCapabilities(state, codecs)
    }

    fun sanitizeUnsupportedOffload(settings: CodecSettings, capabilities: A2dpOffloadCapabilities): CodecSettings {
        val aptxHd = settings.offloadAptxHd && !capabilities.isPermanentlyUnsupported("aptxhd")
        val aac = settings.offloadAac && !capabilities.isPermanentlyUnsupported("aac")
        val ldac = settings.offloadLdac && !capabilities.isPermanentlyUnsupported("ldac")
        if (aptxHd == settings.offloadAptxHd && aac == settings.offloadAac && ldac == settings.offloadLdac) return settings
        return settings.copy(offloadAptxHd = aptxHd, offloadAac = aac, offloadLdac = ldac)
    }

    // 旧版の診断キーと画面表示専用。SoC の情報をフックや設定の可否には使わない。
    fun isSnapdragonSoc(props: Map<String, String>): Boolean {
        val vendor = props["ro.soc.manufacturer"].orEmpty().trim().lowercase()
        return vendor == "qti" || "qualcomm" in vendor
    }

    // 表示・診断専用。メーカーを取得できない場合に限り、型番や基板名を参照する。
    fun isExynosSoc(props: Map<String, String>): Boolean {
        if (isSnapdragonSoc(props)) return false
        val vendor = props["ro.soc.manufacturer"].orEmpty().trim().lowercase()
        if ("samsung" in vendor || "slsi" in vendor) return true
        if (vendor !in missingValues) return false
        return listOf("ro.soc.model", "ro.board.platform", "ro.hardware").any { key ->
            val value = props[key].orEmpty().trim().lowercase()
            "exynos" in value || value.startsWith("s5e")
        }
    }

    // 共通 HAL の適用でも R2.1 / R2.2 のプロパティが立つため、無線の根拠とは分ける。
    fun hasQualcommBluetooth(props: Map<String, String>): Boolean {
        if (props[QCOM_BT_SOC].orEmpty().trim().lowercase() !in missingValues || qhsNvmActive(props)) return true
        if (extractBtNvmFileName(props[QHS_NVM_FILE]) != null) return true
        // ベンダーのバージョン番号だけでは NVM の存在を確認できない。
        return extractBtNvmFileName(props[BT_NV_VER])?.matches(bluetoothNvm) == true
    }

    fun extractBtNvmFileName(raw: String?): String? = raw?.substringAfterLast('|')?.trim()?.takeIf {
        it.lowercase() !in missingValues && it.matches(nvmName) && ".." !in it && !it.endsWith(".mbn", true) &&
            !it.endsWith(".so", true) && !it.contains(".so.", true)
    }

    fun qhsNvmActive(props: Map<String, String>) = props[QHS_NVM] == "1"

    fun qhsNvmState(props: Map<String, String>): QhsNvmState = when {
        qhsNvmActive(props) -> QhsNvmState.ACTIVE
        else -> when (props[QHS_NVM_STATE]) {
            "patch_failed" -> QhsNvmState.PATCH_FAILED
            "unresolved_nvm" -> QhsNvmState.UNRESOLVED_NVM
            "no_metamodule" -> QhsNvmState.NO_METAMODULE
            "mount_failed" -> QhsNvmState.MOUNT_FAILED
            "auto_rollback" -> QhsNvmState.AUTO_ROLLBACK
            "bt_failed" -> QhsNvmState.BT_FAILED
            else -> QhsNvmState.DISABLED
        }
    }

    private fun audioHalActive(props: Map<String, String>) = props[COMPANION] == "1"

    fun aptxAdaptiveCompanionActive(props: Map<String, String>) =
        audioHalActive(props) && hasQualcommBluetooth(props)

    fun sbcXqOffloadCompanionActive(props: Map<String, String> = properties()) =
        audioHalActive(props) && props[SBC_XQ_HAL] == "1"

    fun apmFastSwitchActive(props: Map<String, String> = properties()) = props[APM_FAST_SWITCH] == "1"

    fun companionActive(props: Map<String, String>) =
        audioHalActive(props) || apmFastSwitchActive(props)

    fun companionVersionCode(props: Map<String, String>): Int =
        props[COMPANION_VERSION]?.trim()?.toIntOrNull() ?: 0

    fun isCompanionOutdated(props: Map<String, String>, bundledVersionCode: Int, pendingReboot: Boolean) =
        companionActive(props) && !pendingReboot && companionVersionCode(props) < bundledVersionCode

    fun canSetAptxAdaptive(
        enabled: Boolean, props: Map<String, String>,
        capabilities: A2dpOffloadCapabilities = a2dpOffloadCapabilities(props, propsReported = false),
    ) = !enabled || (aptxAdaptiveCompanionActive(props) && capabilities.allowsAdaptive)

    fun aptxLosslessR22Active(props: Map<String, String> = properties()) =
        aptxAdaptiveCompanionActive(props) && props[APTX_R22] == "true"

    fun companionState(props: Map<String, String> = properties()): CompanionState = when {
        aptxLosslessR22Active(props) -> CompanionState.ACTIVE_R22
        audioHalActive(props) -> CompanionState.ACTIVE
        apmFastSwitchActive(props) -> CompanionState.APM_ONLY
        else -> when (props[COMPANION_STATE]) {
            "no_metamodule" -> CompanionState.NO_METAMODULE
            "mount_failed" -> CompanionState.MOUNT_FAILED
            "patch_failed" -> CompanionState.PATCH_FAILED
            else -> CompanionState.INACTIVE
        }
    }

    fun reportProperties(report: String) = report.lineSequence().filter { '=' in it }
        .associate { it.substringBefore('=') to it.substringAfter('=') }

    // 削除・復帰後も以前の報告が残るため、Companion の各機能は空欄も含めて現在値を使う。
    private val liveKeys = setOf(
        COMPANION, COMPANION_STATE, COMPANION_VERSION, COMPANION_PROC, SBC_XQ_HAL,
        APM_FAST_SWITCH, APM_FAST_SWITCH_STATE, APM_FAST_SWITCH_PROC,
        QHS_NVM, QHS_NVM_STATE, QHS_NVM_FILE,
    )

    fun deviceProperties(current: Map<String, String>, report: String): Map<String, String> {
        val reported = reportProperties(report)
        return current.mapValues { (key, value) ->
            if (key in liveKeys) value else value.ifBlank { reported[key].orEmpty() }
        }
    }

    // 文字数制限のある診断ログでもオフロードの判定根拠が欠けないよう先頭に置く。
    private val keys = listOf(A2DP_OFFLOAD_SUPPORTED, A2DP_OFFLOAD_DISABLED, A2DP_OFFLOAD_CAP) + liveKeys + listOf(
        BT_NV_VER, BT_SNOOP_LOG_MODE,
        "persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support", APTX_R22,
        "ro.soc.manufacturer", "ro.soc.model", "ro.board.platform",
        QCOM_BT_SOC, "vendor.bluetooth_fw_ver",
        "ro.build.version.oneui", "ro.product.model", "ro.product.device", "ro.hardware", "ro.build.display.id",
        "persist.bluetooth.samsung.a2dp_offload.cap", "persist.bluetooth.samsung.a2dp.cap",
    )

    private val systemPropertiesGet: Method? by lazy {
        runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull()
    }

    private fun readSystemProperty(key: String): String =
        runCatching { systemPropertiesGet?.invoke(null, key) as? String }.getOrNull().orEmpty().ifBlank {
            when (key) {
                "ro.soc.manufacturer" -> Build.SOC_MANUFACTURER
                "ro.soc.model" -> Build.SOC_MODEL
                "ro.product.model" -> Build.MODEL
                "ro.product.device" -> Build.DEVICE
                "ro.hardware" -> Build.HARDWARE
                "ro.build.display.id" -> Build.DISPLAY
                else -> ""
            }
        }

    private val propertyCache = SystemPropertyCache(keys, ::readSystemProperty)

    fun properties(): Map<String, String> = propertyCache.properties()

    fun oneUi(props: Map<String, String>): String {
        val raw = props["ro.build.version.oneui"].orEmpty()
        val code = raw.toIntOrNull() ?: return raw.ifBlank { "—" }
        return if (code >= 10000) "${code / 10000}.${code / 100 % 100} ($raw)" else raw
    }
}
