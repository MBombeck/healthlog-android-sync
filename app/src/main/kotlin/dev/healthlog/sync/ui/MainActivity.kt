package dev.healthlog.sync.ui

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ComponentName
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
import androidx.health.connect.client.contracts.ExerciseRouteRequestContract
import dev.healthlog.sync.health.HealthConnectGate
import dev.healthlog.sync.health.Readiness
import androidx.lifecycle.lifecycleScope
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.screen.UsageAccess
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

    /** How long the app had not synced when it was last brought to the front; see [Background.pausedHours]. */
    private val pausedHours = MutableStateFlow<Int?>(null)
    private lateinit var requestPermissions: ActivityResultLauncher<Set<String>>
    private val requestNotifications = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** Health Connect's dialog for one workout's GPS track, which also offers to allow them all. */
    private val requestRoute = registerForActivityResult(ExerciseRouteRequestContract()) { route ->
        val id = askedRoute ?: return@registerForActivityResult
        askedRoute = null
        val points = route?.let { RecordEncoder.route(it) } ?: return@registerForActivityResult
        app.sharedRoutes[id] = points
        lifecycleScope.launch { SyncWorker.syncAfterChange(this@MainActivity) }
    }
    private var askedRoute: String? = null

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
        askedRoute = savedInstanceState?.getString(ASKED_ROUTE)

        setContent {
            HealthLogTheme {
                MainScreen(
                    status = app.appState.status,
                    running = SyncWorker.running(this),
                    online = Connectivity.online(this),
                    importProgress = app.importProgress,
                    openRoutes = app.openRoutes,
                    pairingLink = link,
                    permissions = permissions,
                    pausedHours = pausedHours,
                    onPair = { server, code -> app.pair(server, code) },
                    actions = MainActions(
                        onSyncNow = { lifecycleScope.launch { SyncWorker.syncNow(this@MainActivity) } },
                        // One contract for both: on Android 9 to 13 it opens the Play Store
                        // app's permission screen, on 14 and later the system's.
                        onPermissions = { requestPermissions.launch(RecordKinds.permissions()) },
                        onHealthConnectSettings = { open(HealthConnectGate.settingsIntent()) },
                        onFix = ::fix,
                        onWifiOnly = { on ->
                            lifecycleScope.launch {
                                app.appState.setWifiOnly(on)
                                SyncWorker.schedulePeriodic(this@MainActivity)
                            }
                        },
                        onUsageAccess = ::openUsageAccess,
                        onScreenTimeApps = { on ->
                            lifecycleScope.launch {
                                app.appState.setScreenTimeApps(on)
                                // Sent at once, so names switched off leave the server now,
                                // after a run that may have read the old setting.
                                SyncWorker.syncAfterChange(this@MainActivity)
                            }
                        },
                        onRoutes = ::askForRoutes,
                        onInstallHealthConnect = ::openHealthConnectInStore,
                        onPrivacy = { open(Intent(this, PrivacyActivity::class.java)) },
                        onHistory = { open(Intent(this, HistoryActivity::class.java)) },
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

    private fun askForRoutes() {
        lifecycleScope.launch {
            // One given already waits for its run, and asking for it again would change nothing.
            val id = app.openRoutes.first().firstOrNull { it !in app.sharedRoutes } ?: return@launch
            askedRoute = id
            try {
                requestRoute.launch(id)
            } catch (e: ActivityNotFoundException) {
                open(HealthConnectGate.settingsIntent())
            }
        }
    }

    /** This app's switch where the phone has the direct jump, else the list. */
    private fun openUsageAccess() {
        for (intent in UsageAccess.settingsIntents(this)) {
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            }
        }
    }

    private fun fix(fix: Fix) {
        when (fix) {
            Fix.ALLOW -> open(BatteryExemption.dialog(packageName))
            Fix.BATTERY_SETTINGS -> open(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            Fix.APP_INFO -> openAppInfo()
            Fix.DEVICE_CARE, Fix.AUTOSTART -> openVendorSettings()
            Fix.MAKER_TIPS -> open(Intent(Intent.ACTION_VIEW, Uri.parse(DontKillMyApp.url(Build.MANUFACTURER))))
        }
    }

    private fun openAppInfo() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    /** The maker's screens in order; they move between versions, so the app info catches the rest. */
    private fun openVendorSettings() {
        for (target in VendorSettings.targets(Vendor.of(Build.MANUFACTURER))) {
            val intent = (target.action?.let { Intent(it) } ?: Intent()).apply {
                if (target.cls != null) component = ComponentName(target.pkg, target.cls) else setPackage(target.pkg)
            }
            try {
                startActivity(intent)
                return
            } catch (e: ActivityNotFoundException) {
                continue
            } catch (e: SecurityException) {
                // Not exported on this version.
                continue
            }
        }
        openAppInfo()
    }

    private fun installed(pkg: String): Boolean = try {
        packageManager.getPackageInfo(pkg, 0)
        true
    } catch (e: PackageManager.NameNotFoundException) {
        false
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
        outState.putString(ASKED_ROUTE, askedRoute)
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
            val status = app.appState.status.first()
            if (!status.paired) return@launch
            // Read before the sync on opening can move it.
            pausedHours.value = Background.pausedHours(status.lastSuccessAt, System.currentTimeMillis())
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
        val restricted = getSystemService(ActivityManager::class.java).isBackgroundRestricted
        val vendorFix = VendorSettings.fix(Vendor.of(Build.MANUFACTURER), ::installed)
        val readiness = HealthConnectGate.check(this)
        val usageAccess = UsageAccess.granted(this)
        if (readiness != Readiness.READY) {
            permissions.value = PermissionSummary(
                readiness = readiness,
                usageAccess = usageAccess,
                batteryUnrestricted = unrestricted,
                backgroundRestricted = restricted,
                vendorFix = vendorFix,
            )
            if (HealthConnectGate.storeCanFix(readiness) && !storeOffered) {
                storeOffered = true
                openHealthConnectInStore()
            }
            return
        }
        // The gate opens at once; the permission counts follow.
        permissions.value = permissions.value.copy(
            readiness = Readiness.READY,
            usageAccess = usageAccess,
            batteryUnrestricted = unrestricted,
            backgroundRestricted = restricted,
            vendorFix = vendorFix,
        )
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
                routes = RecordKinds.ROUTES in granted,
                usageAccess = usageAccess,
                batteryUnrestricted = unrestricted,
                backgroundRestricted = restricted,
                vendorFix = vendorFix,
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
private const val ASKED_ROUTE = "asked_route"

data class PermissionSummary(
    val readiness: Readiness = Readiness.READY,
    val grantedTypes: Int = 0,
    val totalTypes: Int = RecordKinds.all.size,
    val background: Boolean = false,
    val history: Boolean = false,
    /** GPS tracks of workouts are allowed as a whole. Health Connect as an app (Android 9 to 13) does not say. */
    val routes: Boolean = false,
    val batteryUnrestricted: Boolean = false,
    /** The user set the app's battery use to "Restricted". */
    val backgroundRestricted: Boolean = false,
    /** The maker's button on the background card, see [VendorSettings.fix]. */
    val vendorFix: Fix = Fix.MAKER_TIPS,
    /** Usage access for screen time, see [UsageAccess]. */
    val usageAccess: Boolean = false,
)
