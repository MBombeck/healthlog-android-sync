package dev.healthlog.sync.ui

import android.Manifest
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
            SyncTheme {
                MainScreen(
                    status = app.appState.status,
                    pairingLink = link,
                    permissions = permissions,
                    onPair = { server, code -> app.pair(server, code) },
                    onSyncNow = { SyncWorker.syncNow(this) },
                    onPermissions = { requestPermissions.launch(RecordKinds.permissions()) },
                    onBattery = { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) },
                    onBatteryHelp = {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(DontKillMyApp.url(Build.MANUFACTURER))))
                    },
                    onPrivacy = { startActivity(Intent(this, PrivacyActivity::class.java)) },
                    onDisconnect = { lifecycleScope.launch { app.disconnect() } },
                )
            }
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

data class PermissionSummary(
    val available: Boolean = true,
    val grantedTypes: Int = 0,
    val totalTypes: Int = RecordKinds.all.size,
    val background: Boolean = false,
    val history: Boolean = false,
    val batteryUnrestricted: Boolean = false,
)
