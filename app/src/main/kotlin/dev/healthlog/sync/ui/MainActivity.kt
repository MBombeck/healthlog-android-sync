package dev.healthlog.sync.ui

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.PermissionController
import androidx.lifecycle.lifecycleScope
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.SyncWorker
import dev.healthlog.sync.ui.theme.HealthLogTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app get() = application as SyncApp
    private val link = MutableStateFlow<PairingLink?>(null)
    private val permissions = MutableStateFlow(PermissionSummary())
    private lateinit var requestPermissions: ActivityResultLauncher<Set<String>>
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestPermissions = registerForActivityResult(
            PermissionController.createRequestPermissionResultContract(),
        ) { refreshPermissions() }
        link.value = intent?.dataString?.let(PairingLink::parse)

        setContent {
            HealthLogTheme {
                MainScreen(
                    status = app.appState.status,
                    pairingLink = link,
                    permissions = permissions,
                    onPair = { server, code -> app.pair(server, code) },
                    actions = MainActions(
                        onSyncNow = { SyncWorker.syncNow(this) },
                        onPermissions = { requestPermissions.launch(RecordKinds.permissions()) },
                        onBattery = { open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
                        onBatteryHelp = { open(Intent(Intent.ACTION_VIEW, Uri.parse(DontKillMyApp.url(Build.MANUFACTURER)))) },
                        onInstallHealthConnect = ::openHealthConnectInStore,
                        onPrivacy = { open(Intent(this, PrivacyActivity::class.java)) },
                        onDisconnect = { lifecycleScope.launch { app.disconnect() } },
                    ),
                )
            }
        }
    }

    private fun open(intent: Intent) {
        try {
            startActivity(intent)
        } catch (e: ActivityNotFoundException) {
            // Nothing on this phone handles it; the screen stays as it is.
        }
    }

    /** Health Connect is updated through the Play Store, as Google documents for a missing or old provider. */
    private fun openHealthConnectInStore() {
        val market = Intent(Intent.ACTION_VIEW, Uri.parse("market://details?id=$HEALTH_CONNECT&url=healthconnect%3A%2F%2Fonboarding"))
            .setPackage("com.android.vending")
        try {
            startActivity(market)
        } catch (e: ActivityNotFoundException) {
            open(Intent(Intent.ACTION_VIEW, Uri.parse("https://play.google.com/store/apps/details?id=$HEALTH_CONNECT")))
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        link.value = intent.dataString?.let(PairingLink::parse)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        lifecycleScope.launch {
            app.appState.dropOrphanedPairing()
            if (!app.appState.status.first().paired) return@launch
            // Re-enqueue in case an update or a force stop dropped the schedule,
            // and use the moment in front for a sync.
            SyncWorker.schedulePeriodic(this@MainActivity)
            SyncWorker.syncNow(this@MainActivity)
            askForNotificationsOnce()
        }
    }

    /** Problems only the user can fix arrive as a notification, so ask once after pairing. */
    private suspend fun askForNotificationsOnce() {
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (app.appState.firstNotificationAsk()) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun refreshPermissions() {
        val unrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            permissions.value = PermissionSummary(available = false, batteryUnrestricted = unrestricted)
            return
        }
        lifecycleScope.launch {
            val granted = HealthConnectClient.getOrCreate(this@MainActivity)
                .permissionController.getGrantedPermissions()
            permissions.value = PermissionSummary(
                available = true,
                grantedTypes = RecordKinds.all.count { it.readPermission in granted },
                totalTypes = RecordKinds.all.size,
                background = RecordKinds.BACKGROUND in granted,
                history = RecordKinds.HISTORY in granted,
                batteryUnrestricted = unrestricted,
            )
        }
    }
}

private const val HEALTH_CONNECT = "com.google.android.apps.healthdata"

data class PermissionSummary(
    val available: Boolean = true,
    val grantedTypes: Int = 0,
    val totalTypes: Int = RecordKinds.all.size,
    val background: Boolean = false,
    val history: Boolean = false,
    val batteryUnrestricted: Boolean = false,
)
