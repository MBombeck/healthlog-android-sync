package dev.healthlog.sync.screen

import android.content.Context
import android.content.Intent

/**
 * The Play build has no screen time: Google Play reserves a view of the
 * installed apps for an app's main purpose, and this one's is Health Connect.
 * The server lists the metric all the same; nothing here answers to it.
 */
object UsageAccess {
    const val OFFERED = false

    fun source(context: Context, appLevel: suspend () -> Boolean): ScreenTimeSource? = null

    fun granted(context: Context): Boolean = false

    fun settingsIntents(context: Context): List<Intent> = emptyList()
}
