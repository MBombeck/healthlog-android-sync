package dev.healthlog.sync.ui

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.provider.Settings

/** The GitHub build asks for the battery exemption with the system's own dialog. */
object BatteryExemption {
    const val DIRECT_DIALOG = true

    @SuppressLint("BatteryLife")
    fun dialog(packageName: String): Intent =
        Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
}
