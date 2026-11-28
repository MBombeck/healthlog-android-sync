package dev.healthlog.sync.ui

import androidx.annotation.StringRes
import dev.healthlog.sync.R
import dev.healthlog.sync.SyncError

/** The text for an error code, shared by the status screen and the notification. */
@StringRes
fun errorText(code: String): Int = when (code) {
    SyncError.UNAUTHORIZED -> R.string.error_unauthorized
    SyncError.OFFLINE -> R.string.error_offline
    SyncError.NO_PERMISSION -> R.string.error_no_permission
    SyncError.NO_BACKGROUND -> R.string.error_no_background
    SyncError.HEALTH_CONNECT_UNAVAILABLE -> R.string.error_health_connect_unavailable
    SyncError.APP_TOO_OLD -> R.string.error_app_too_old
    SyncError.RATE_LIMITED -> R.string.error_rate_limited
    SyncError.RESTORED -> R.string.error_restored
    else -> R.string.error_server
}
