package net.ryuya_dev.galaxycodectools

import android.os.Build

internal fun isSnapdragonEnvironment(
    socManufacturer: String,
    qcomBtSoc: String,
    boardPlatform: String,
): Boolean {
    val vendor = socManufacturer.trim().lowercase()
    val board = boardPlatform.trim().lowercase()
    // 他社の SoC と Qualcomm 製の無線チップが組み合わされる場合を除く。
    if (listOf("exynos", "mediatek", "tensor", "s5e", "mtk", "google", "samsung")
            .any { vendor.contains(it) || board.startsWith(it) } ||
        board.matches(Regex("mt[0-9].*|gs[0-9].*|zuma.*"))) return false
    return vendor == "qti" || vendor.contains("qualcomm") || qcomBtSoc.isNotBlank()
}

internal fun isSamsungSnapdragon(manufacturer: String, props: Map<String, String>): Boolean {
    if (!manufacturer.equals("samsung", true)) return false
    val vendor = props["ro.soc.manufacturer"].orEmpty()
    val radio = props["persist.vendor.qcom.bluetooth.soc"].orEmpty()
    // 無線チップだけが Qualcomm 製の場合は型番やハードウェア名の除外判定も優先する。
    return listOf("ro.board.platform", "ro.soc.model", "ro.hardware").all {
        isSnapdragonEnvironment(vendor, radio, props[it].orEmpty())
    }
}

internal enum class CompanionState { ACTIVE_R22, ACTIVE, NO_METAMODULE, MOUNT_FAILED, PATCH_FAILED, INACTIVE }
internal enum class QhsNvmState {
    ACTIVE, DISABLED, PATCH_FAILED, UNRESOLVED_NVM, NO_METAMODULE, MOUNT_FAILED, AUTO_ROLLBACK, BT_FAILED,
}

internal object SnapdragonGuard {
    const val COMPANION = "debug.galaxycodectools.aptx_ad_hal"
    const val COMPANION_STATE = "debug.galaxycodectools.aptx_ad_hal_state"
    const val COMPANION_VERSION = "debug.galaxycodectools.aptx_ad_hal_ver"
    const val COMPANION_PROC = "debug.galaxycodectools.aptx_ad_hal_proc"
    const val APM_FAST_SWITCH = "debug.galaxycodectools.apm_fast_switch"
    const val APM_FAST_SWITCH_STATE = "debug.galaxycodectools.apm_fast_switch_state"
    const val APM_FAST_SWITCH_PROC = "debug.galaxycodectools.apm_fast_switch_proc"
    const val APTX_R22 = "persist.vendor.qcom.bluetooth.aptxadaptiver2_2_support"
    const val QHS_NVM = "debug.galaxycodectools.qhs_nvm"
    const val QHS_NVM_STATE = "debug.galaxycodectools.qhs_nvm_state"
    const val QHS_NVM_FILE = "debug.galaxycodectools.qhs_nvm_file"
    const val BT_NV_VER = "vendor.bluetooth_nv_ver"
    const val BT_SNOOP_LOG_MODE = "persist.bluetooth.btsnooplogmode"
    const val QHS_MIN_COMPANION_VERSION_CODE = 30

    private val nvmName = Regex("[A-Za-z0-9][A-Za-z0-9._-]*")

    fun extractBtNvmFileName(raw: String?): String? = raw?.substringAfterLast('|')?.trim()?.takeIf {
        it.matches(nvmName) && ".." !in it && !it.endsWith(".mbn", true) &&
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

    fun aptxAdaptiveCompanionActive(props: Map<String, String> = properties()) = props[COMPANION] == "1"

    fun apmFastSwitchActive(props: Map<String, String> = properties()) = props[APM_FAST_SWITCH] == "1"

    fun companionActive(props: Map<String, String>) =
        aptxAdaptiveCompanionActive(props) || apmFastSwitchActive(props)

    fun companionVersionCode(props: Map<String, String>): Int =
        props[COMPANION_VERSION]?.trim()?.toIntOrNull() ?: 0

    fun isCompanionOutdated(props: Map<String, String>, bundledVersionCode: Int, pendingReboot: Boolean) =
        companionActive(props) && !pendingReboot && companionVersionCode(props) < bundledVersionCode

    fun canSetAptxAdaptive(enabled: Boolean, props: Map<String, String>) =
        !enabled || aptxAdaptiveCompanionActive(props)

    fun aptxLosslessR22Active(props: Map<String, String> = properties()) =
        aptxAdaptiveCompanionActive(props) && props[APTX_R22] == "true"

    fun companionState(props: Map<String, String> = properties()): CompanionState = when {
        aptxLosslessR22Active(props) -> CompanionState.ACTIVE_R22
        aptxAdaptiveCompanionActive(props) -> CompanionState.ACTIVE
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
        COMPANION, COMPANION_STATE, COMPANION_VERSION, COMPANION_PROC,
        APM_FAST_SWITCH, APM_FAST_SWITCH_STATE, APM_FAST_SWITCH_PROC,
        QHS_NVM, QHS_NVM_STATE, QHS_NVM_FILE,
    )

    fun deviceProperties(current: Map<String, String>, report: String): Map<String, String> {
        val reported = reportProperties(report)
        return current.mapValues { (key, value) ->
            if (key in liveKeys) value else value.ifBlank { reported[key].orEmpty() }
        }
    }

    private val keys = liveKeys + listOf(
        BT_NV_VER, BT_SNOOP_LOG_MODE,
        "persist.vendor.qcom.bluetooth.aptxadaptiver2_1_support", APTX_R22,
        "ro.soc.manufacturer", "ro.soc.model", "ro.board.platform",
        "persist.vendor.qcom.bluetooth.soc", "vendor.bluetooth_fw_ver",
        "ro.build.version.oneui", "ro.product.model", "ro.product.device", "ro.hardware", "ro.build.display.id",
        "ro.bluetooth.a2dp_offload.supported", "persist.bluetooth.a2dp_offload.cap",
        "persist.bluetooth.samsung.a2dp_offload.cap", "persist.bluetooth.samsung.a2dp.cap",
    )

    fun properties(): Map<String, String> {
        val get = runCatching {
            Class.forName("android.os.SystemProperties").getMethod("get", String::class.java)
        }.getOrNull()
        return keys.associateWith { key ->
            runCatching { get?.invoke(null, key) as? String }.getOrNull().orEmpty().ifBlank {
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
        }
    }

    fun oneUi(props: Map<String, String>): String {
        val raw = props["ro.build.version.oneui"].orEmpty()
        val code = raw.toIntOrNull() ?: return raw.ifBlank { "—" }
        return if (code >= 10000) "${code / 10000}.${code / 100 % 100} ($raw)" else raw
    }

    fun supported(props: Map<String, String>) = isSamsungSnapdragon(Build.MANUFACTURER, props)
}
