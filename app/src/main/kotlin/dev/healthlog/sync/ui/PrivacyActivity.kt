package dev.healthlog.sync.ui

import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.annotation.StringRes
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import dev.healthlog.sync.R
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.ui.theme.CardTitle
import dev.healthlog.sync.ui.theme.HealthLogTheme
import dev.healthlog.sync.ui.theme.NavRow
import dev.healthlog.sync.ui.theme.Page
import dev.healthlog.sync.ui.theme.PageHeader
import dev.healthlog.sync.ui.theme.RowGroup
import dev.healthlog.sync.ui.theme.Space

/**
 * The privacy policy. Health Connect opens it from its permission screen
 * (ACTION_SHOW_PERMISSIONS_RATIONALE, and VIEW_PERMISSION_USAGE through the
 * activity-alias on Android 14+). Required for every app that reads health data.
 * Android 9 to 13 use the first action, 14 and later the second.
 */
class PrivacyActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent { HealthLogTheme { PrivacyContent(onFull = ::openPolicy) } }
    }

    private fun openPolicy() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(POLICY)))
        } catch (e: ActivityNotFoundException) {
            // No browser on this phone; the points above say the same in short.
        }
    }

    private companion object {
        const val POLICY = "https://healthlog.dev/privacy#android"
    }
}

/** The points of the policy, each a title and what is behind it; docs/privacy.md has them in full. */
internal val privacyPoints = listOfNotNull(
    R.string.privacy_server_title to R.string.privacy_server,
    R.string.privacy_sent_title to R.string.privacy_sent,
    R.string.routes_title to R.string.privacy_routes,
    R.string.privacy_background_title to R.string.privacy_background,
    R.string.privacy_phone_title to R.string.privacy_phone,
    (R.string.privacy_screen_time_title to R.string.privacy_screen_time).takeIf { UsageAccess.OFFERED },
    R.string.privacy_nobody_title to R.string.privacy_nobody,
    R.string.privacy_encrypted_title to R.string.privacy_encrypted,
    R.string.privacy_readonly_title to R.string.privacy_readonly,
    R.string.privacy_disconnect_title to R.string.privacy_disconnect,
    R.string.privacy_medical_title to R.string.privacy_medical,
    R.string.privacy_contact_title to R.string.privacy_contact,
    R.string.privacy_source_title to R.string.privacy_source,
)

/** The policy in short, and the way to the whole of it. */
@Composable
fun PrivacyContent(onFull: () -> Unit) {
    Page {
        PageHeader(stringResource(R.string.privacy), stringResource(R.string.privacy_subtitle))
        RowGroup(*privacyPoints.map { (title, text) -> @Composable { Point(title, text) } }.toTypedArray())
        RowGroup({ NavRow(stringResource(R.string.privacy_full), onFull) })
    }
}

@Composable
private fun Point(@StringRes title: Int, @StringRes text: Int) {
    Column(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = Space.lg, vertical = Space.md),
        verticalArrangement = Arrangement.spacedBy(Space.xs),
    ) {
        CardTitle(stringResource(title), stringResource(text))
    }
}
