package net.ryuya_dev.galaxycodectools

import android.content.Context
import com.google.android.material.color.DynamicColors

internal fun isMaterialYouSupported() = DynamicColors.isDynamicColorAvailable()

internal fun isMaterialYouEnabled(context: Context) =
    context.getSharedPreferences("app_ui", Context.MODE_PRIVATE).getBoolean("dynamic", true)

internal fun setMaterialYouEnabled(context: Context, enabled: Boolean) {
    context.getSharedPreferences("app_ui", Context.MODE_PRIVATE).edit().putBoolean("dynamic", enabled).apply()
}

