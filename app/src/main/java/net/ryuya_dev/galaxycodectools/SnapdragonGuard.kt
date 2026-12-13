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

internal object SnapdragonGuard {
    private val keys = listOf(
        "ro.soc.manufacturer", "ro.soc.model", "ro.board.platform",
        "persist.vendor.qcom.bluetooth.soc", "vendor.bluetooth_fw_ver",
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
                    else -> ""
                }
            }
        }
    }

    fun supported(props: Map<String, String>) =
        Build.MANUFACTURER.equals("samsung", true) && isSnapdragonEnvironment(
            props.getValue(keys[0]), props.getValue(keys[3]), props.getValue(keys[2]),
        )
}
