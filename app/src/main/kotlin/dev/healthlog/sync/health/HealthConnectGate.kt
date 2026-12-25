package dev.healthlog.sync.health

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.HealthConnectFeatures
import dev.healthlog.sync.SyncError

/**
 * Whether Health Connect on this phone can carry the whole sync.
 *
 * On Android 14 and later Health Connect is part of the system. On Android 9
 * to 13 it is an app from the Play Store, and background and history reads
 * exist only in a recent enough version of it. Either way the same two
 * questions decide: is Health Connect there and current ([HealthConnectClient.getSdkStatus]),
 * and does it offer both reads the sync promises ([HealthConnectFeatures.getFeatureStatus]).
 * A phone that cannot answer yes to both is turned away instead of being
 * synced in part (only while open, or only the last 30 days).
 */
enum class Readiness {
    READY,

    /** Missing or too old. The Play Store installs or updates it. */
    INSTALL_OR_UPDATE,

    /** Installed, but without background or history reads. An update of Health Connect brings them. */
    FEATURES_MISSING,

    /** Not available on this phone at all, for example without the Play Store. */
    UNSUPPORTED,
}

object HealthConnectGate {
    const val PROVIDER = "com.google.android.apps.healthdata"
    private const val PLAY_STORE = "com.android.vending"

    /** The reads the sync rests on: in the background, and further back than 30 days. */
    val REQUIRED_FEATURES = listOf(
        HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_IN_BACKGROUND,
        HealthConnectFeatures.FEATURE_READ_HEALTH_DATA_HISTORY,
    )

    fun readiness(sdkStatus: Int, featureStatus: (Int) -> Int): Readiness = when (sdkStatus) {
        HealthConnectClient.SDK_AVAILABLE ->
            if (REQUIRED_FEATURES.all { featureStatus(it) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE }) {
                Readiness.READY
            } else {
                Readiness.FEATURES_MISSING
            }
        HealthConnectClient.SDK_UNAVAILABLE_PROVIDER_UPDATE_REQUIRED -> Readiness.INSTALL_OR_UPDATE
        else -> Readiness.UNSUPPORTED
    }

    /** Asked on every app start and before every sync run. */
    fun check(context: Context): Readiness {
        val sdk = HealthConnectClient.getSdkStatus(context)
        if (sdk != HealthConnectClient.SDK_AVAILABLE) return readiness(sdk) { HealthConnectFeatures.FEATURE_STATUS_UNAVAILABLE }
        val features = HealthConnectClient.getOrCreate(context).features
        return readiness(sdk, features::getFeatureStatus)
    }

    /** The status code a sync run records when it stops at the gate. */
    fun errorCode(readiness: Readiness): String? = when (readiness) {
        Readiness.READY -> null
        Readiness.INSTALL_OR_UPDATE -> SyncError.HEALTH_CONNECT_UNAVAILABLE
        Readiness.FEATURES_MISSING -> SyncError.HEALTH_CONNECT_OUTDATED
        Readiness.UNSUPPORTED -> SyncError.HEALTH_CONNECT_UNSUPPORTED
    }

    /** From Android 14 on Health Connect is part of the system, and the Play Store has nothing for it. */
    private val inSystem: Boolean get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE

    /** The Play Store can fix these two, where Health Connect is an app; for [Readiness.UNSUPPORTED] there is nothing to offer. */
    fun storeCanFix(readiness: Readiness): Boolean =
        !inSystem && (readiness == Readiness.INSTALL_OR_UPDATE || readiness == Readiness.FEATURES_MISSING)

    /**
     * Where Health Connect is installed or updated, the first that opens. In
     * the system it comes with the Google Play system updates; their page has
     * no public name, so the security settings, where it is linked, stand in.
     */
    fun updateIntents(context: Context): List<Intent> =
        if (inSystem) {
            listOf(Intent("android.settings.MODULE_UPDATE_SETTINGS"), Intent(Settings.ACTION_SECURITY_SETTINGS))
        } else {
            listOf(storeIntent(context), storeWebIntent())
        }

    /**
     * Health Connect's page in the Play Store, in the overlay Google documents
     * for a missing or old provider. Installing and updating are the same page.
     */
    fun storeIntent(context: Context): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$PROVIDER&url=healthconnect%3A%2F%2Fonboarding"))
            .setPackage(PLAY_STORE)
            .putExtra("overlay", true)
            .putExtra("callerId", context.packageName)

    /** The same page in a browser, for a phone whose Play Store does not answer the intent above. */
    fun storeWebIntent(): Intent =
        Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$PROVIDER"))

    /**
     * Health Connect's own settings, where the user changes what the app may
     * read. Android 14 and later open the system screen, 9 to 13 the Play
     * Store app's; the client picks the action for the running version.
     */
    fun settingsIntent(): Intent = Intent(HealthConnectClient.ACTION_HEALTH_CONNECT_SETTINGS)
}
