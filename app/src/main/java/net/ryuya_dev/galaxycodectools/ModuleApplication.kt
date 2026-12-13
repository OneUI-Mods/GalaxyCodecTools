package net.ryuya_dev.galaxycodectools

import android.app.Application
import com.google.android.material.color.DynamicColors
import com.google.android.material.color.DynamicColorsOptions

class ModuleApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        val options = DynamicColorsOptions.Builder()
            .setPrecondition { _, _ -> isMaterialYouEnabled(this) }
            .build()
        DynamicColors.applyToActivitiesIfAvailable(this, options)
    }
}
