package dev.healthlog.sync.ui

import android.content.Intent
import android.provider.Settings

/** The Play build leads to the system's list: Google Play does not allow the direct dialog for a periodic sync. */
object BatteryExemption {
    const val DIRECT_DIALOG = false

    fun dialog(packageName: String): Intent = Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
}
