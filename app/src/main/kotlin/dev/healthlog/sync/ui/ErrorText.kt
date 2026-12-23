package dev.healthlog.sync.ui

import androidx.annotation.StringRes
import dev.healthlog.sync.R
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.ui.theme.Tone

/** The sentence for an error code, shared by the status screen and the notification. */
@StringRes
fun errorText(code: String): Int = when (code) {
    SyncError.UNAUTHORIZED -> R.string.error_unauthorized
    SyncError.OFFLINE -> R.string.error_offline
    SyncError.NO_PERMISSION -> R.string.error_no_permission
    SyncError.NO_BACKGROUND -> R.string.error_no_background
    SyncError.HEALTH_CONNECT_UNAVAILABLE -> R.string.error_health_connect_unavailable
    SyncError.HEALTH_CONNECT_OUTDATED -> R.string.error_health_connect_outdated
    SyncError.HEALTH_CONNECT_UNSUPPORTED -> R.string.error_health_connect_unsupported
    SyncError.APP_TOO_OLD -> R.string.error_app_too_old
    SyncError.RATE_LIMITED -> R.string.error_rate_limited
    SyncError.HEALTH_CONNECT_BUSY -> R.string.error_server
    SyncError.RESTORED -> R.string.error_restored
    SyncError.SOME_NOT_ALLOWED -> R.string.error_no_permission
    else -> R.string.error_server
}

/** The short title for an error code. */
@StringRes
fun errorTitle(code: String): Int = when (code) {
    SyncError.UNAUTHORIZED -> R.string.error_unauthorized_title
    SyncError.OFFLINE -> R.string.error_offline_title
    SyncError.NO_PERMISSION -> R.string.error_no_permission_title
    SyncError.NO_BACKGROUND -> R.string.error_no_background_title
    SyncError.HEALTH_CONNECT_UNAVAILABLE -> R.string.error_health_connect_unavailable_title
    SyncError.HEALTH_CONNECT_OUTDATED -> R.string.error_health_connect_outdated_title
    SyncError.HEALTH_CONNECT_UNSUPPORTED -> R.string.error_health_connect_unsupported_title
    SyncError.APP_TOO_OLD -> R.string.error_app_too_old_title
    SyncError.RATE_LIMITED -> R.string.error_rate_limited_title
    SyncError.HEALTH_CONNECT_BUSY -> R.string.error_health_connect_busy_title
    SyncError.RESTORED -> R.string.error_restored_title
    SyncError.SOME_NOT_ALLOWED -> R.string.error_some_not_allowed_title
    else -> R.string.error_server_title
}

/** Problems only the user can fix are errors; the app waits out the rest on its own. */
fun errorTone(code: String): Tone = when (code) {
    in SyncError.needsUser -> Tone.Error
    SyncError.SERVER -> Tone.Warning
    else -> Tone.Neutral
}
