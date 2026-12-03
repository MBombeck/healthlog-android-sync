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
import dev.healthlog.sync.health.HealthConnectGate
import dev.healthlog.sync.health.Readiness
import androidx.lifecycle.lifecycleScope
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.Connectivity
import dev.healthlog.sync.sync.Notifier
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

    /** The Play Store opens by itself once per start when Health Connect needs it, after that only on a tap. */
    private var storeOffered = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestPermissions = registerForActivityResult(
            PermissionController.createRequestPermissionResultContract(),
        ) { refreshPermissions() }
        link.value = intent?.dataString?.let(PairingLink::parse)
        storeOffered = savedInstanceState?.getBoolean(STORE_OFFERED) ?: false

        setContent {
            HealthLogTheme {
                MainScreen(
                    status = app.appState.status,
                    running = SyncWorker.running(this),
                    online = Connectivity.online(this),
                    importProgress = app.importProgress,
                    pairingLink = link,
                    permissions = permissions,
                    onPair = { server, code -> app.pair(server, code) },
                    actions = MainActions(
                        onSyncNow = { lifecycleScope.launch { SyncWorker.syncNow(this@MainActivity) } },
                        // One contract for both: on Android 9 to 13 it opens the Play Store
                        // app's permission screen, on 14 and later the system's.
                        onPermissions = { requestPermissions.launch(RecordKinds.permissions()) },
                        onHealthConnectSettings = { open(HealthConnectGate.settingsIntent()) },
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

    /** Health Connect is installed and updated through the Play Store, as Google documents for a missing or old provider. */
    private fun openHealthConnectInStore() {
        try {
            startActivity(HealthConnectGate.storeIntent(this))
        } catch (e: ActivityNotFoundException) {
            open(HealthConnectGate.storeWebIntent())
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putBoolean(STORE_OFFERED, storeOffered)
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
            // Behind the Health Connect gate the screen already says what is wrong.
            if (permissions.value.readiness == Readiness.READY) SyncWorker.syncOnOpen(this@MainActivity)
            askForNotificationsOnce()
        }
    }

    /** Problems only the user can fix arrive as a notification, so ask once after pairing. */
    private suspend fun askForNotificationsOnce() {
        // Before Android 13 notifications need no runtime permission.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        if (app.appState.firstNotificationAsk()) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun refreshPermissions() {
        val unrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val readiness = HealthConnectGate.check(this)
        if (readiness != Readiness.READY) {
            permissions.value = PermissionSummary(readiness = readiness, batteryUnrestricted = unrestricted)
            if (HealthConnectGate.storeCanFix(readiness) && !storeOffered) {
                storeOffered = true
                openHealthConnectInStore()
            }
            return
        }
        // The gate opens at once; the permission counts follow.
        permissions.value = permissions.value.copy(readiness = Readiness.READY, batteryUnrestricted = unrestricted)
        lifecycleScope.launch {
            val client = HealthConnectClient.getOrCreate(this@MainActivity)
            val granted = client.permissionController.getGrantedPermissions()
            // Only the types this phone's Health Connect has, so the count can
            // reach its total on a phone without mindfulness or skin temperature.
            val kinds = RecordKinds.all.filter { RecordKinds.isAvailable(it, client.features) }
            val summary = PermissionSummary(
                readiness = Readiness.READY,
                grantedTypes = kinds.count { it.readPermission in granted },
                totalTypes = kinds.size,
                background = RecordKinds.BACKGROUND in granted,
                history = RecordKinds.HISTORY in granted,
                batteryUnrestricted = unrestricted,
            )
            permissions.value = summary
            // An error about permissions that are granted by now goes at once,
            // not when the next run gets round to it.
            val appState = app.appState
            if (SyncError.settledByPermissions(appState.lastError(), summary.grantedTypes > 0, summary.background)) {
                appState.clearError()
                Notifier.clearProblem(this@MainActivity)
            }
        }
    }
}

private const val STORE_OFFERED = "store_offered"

data class PermissionSummary(
    val readiness: Readiness = Readiness.READY,
    val grantedTypes: Int = 0,
    val totalTypes: Int = RecordKinds.all.size,
    val background: Boolean = false,
    val history: Boolean = false,
    val batteryUnrestricted: Boolean = false,
)
