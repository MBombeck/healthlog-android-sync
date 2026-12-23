package dev.healthlog.sync.ui

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.Bundle
import android.os.SystemClock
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
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.sync.Connectivity
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.sync.SyncWorker
import dev.healthlog.sync.ui.theme.HealthLogTheme
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val app get() = application as SyncApp
    private val link = MutableStateFlow<PairingLink?>(null)
    private val permissions = MutableStateFlow(PermissionSummary())

    /** How long the app had not synced when it was last brought to the front; see [Background.pausedHours]. */
    private val pausedHours = MutableStateFlow<Int?>(null)
    private lateinit var requestPermissions: ActivityResultLauncher<Set<String>>

    /** The screen before Health Connect's dialog is open, see [DataContent]. */
    private val choosing = MutableStateFlow(false)

    /** What the last permission request asked for, and when. */
    private var asked = emptySet<String>()
    private var askedAt = 0L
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
        ) { granted ->
            refreshPermissions()
            // After two refusals Health Connect answers at once and shows
            // nothing; its settings are the way that is left then.
            val shown = SystemClock.elapsedRealtime() - askedAt > REQUEST_SHOWN_MS
            if (!shown && !granted.containsAll(asked)) open(HealthConnectGate.settingsIntent())
            asked = emptySet()
            // After a run that may have started before the user chose, and
            // expedited: it gets going even if the user leaves the app now.
            lifecycleScope.launch { SyncWorker.syncAfterChange(this@MainActivity, expedited = true) }
        }
        // The activity keeps the link until it is used or dropped. Its intent
        // comes again with every rebuild and must not bring a spent link back.
        if (savedInstanceState == null) intent?.pairingLink()?.let(::ask) else link.value = savedInstanceState.pairingLink()
        storeOffered = savedInstanceState?.getBoolean(STORE_OFFERED) ?: false
        askedRoute = savedInstanceState?.getString(ASKED_ROUTE)
        choosing.value = savedInstanceState?.getBoolean(CHOOSING) ?: false
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                app.attempt.collect { if (it?.result == SyncApp.PairResult.Ok) paired(it) }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                // What the server takes and what is switched on decide what the access card counts.
                app.appState.status.map { it.usefulTypes to it.groupsOff }.distinctUntilChanged().drop(1).collect { refreshPermissions() }
            }
        }

        setContent {
            HealthLogTheme {
                MainScreen(
                    status = app.appState.status,
                    work = SyncWorker.work(this),
                    net = Connectivity.watch(this),
                    importProgress = app.importProgress,
                    openRoutes = app.openRoutes,
                    pairingLink = link,
                    permissions = permissions,
                    pausedHours = pausedHours,
                    attempt = app.attempt,
                    choosing = choosing,
                    offerProblem = app.offerProblem,
                    onPair = app::pair,
                    actions = MainActions(
                        onSyncNow = { lifecycleScope.launch { SyncWorker.syncNow(this@MainActivity) } },
                        onChooseData = ::chooseData,
                        onData = ::goToHealthConnect,
                        onDataBack = { choosing.value = false },
                        onHealthConnectSettings = { open(HealthConnectGate.settingsIntent()) },
                        onFix = ::fix,
                        onWifiOnly = { on ->
                            lifecycleScope.launch {
                                app.appState.setWifiOnly(on)
                                SyncWorker.networkChoiceChanged(this@MainActivity)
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
                        onLater = ::putOff,
                        onDropLink = ::dropLink,
                    ),
                )
            }
        }
    }

    /** A link came in: a new question, whatever became of the last one. */
    private fun ask(incoming: PairingLink) {
        app.forgetAttempt()
        link.value = incoming
    }

    private fun dropLink() {
        app.forgetAttempt()
        link.value = null
    }

    /** The phone is paired: goes straight on to the next step, also when the last connection left permissions behind. */
    private fun paired(attempt: SyncApp.PairAttempt) {
        app.forgetAttempt()
        // Another link that came in meanwhile is still a question.
        if (link.value == PairingLink(attempt.server, attempt.code)) link.value = null
        chooseData()
    }

    private fun chooseData() {
        choosing.value = true
        app.askOffer()
    }

    /**
     * The user has read where the data goes, picked the groups that are [on]
     * and went on. One contract for all versions: on Android 9 to 13 it opens
     * the Play Store app's permission screen, on 14 and later the system's.
     */
    private fun goToHealthConnect(on: Set<DataGroup>) {
        lifecycleScope.launch {
            val offered = permissions.value.offered(app.appState.status.first().usefulTypes ?: return@launch)
            app.appState.agree(offered.map { it.group }.toSet(), on)
            asked = RecordKinds.permissions(offered.filter { it.group in on })
            askedAt = SystemClock.elapsedRealtime()
            requestPermissions.launch(asked)
            choosing.value = false
        }
    }

    private fun putOff(hold: Hold) {
        lifecycleScope.launch { app.appState.putOff(hold.name) }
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
            Fix.NEVER_SLEEPING, Fix.AUTOSTART -> openVendorSettings()
            Fix.MAKER_TIPS -> open(Intent(Intent.ACTION_VIEW, Uri.parse(DontKillMyApp.url(Build.MANUFACTURER))))
        }
    }

    private fun openAppInfo() =
        open(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))

    /** The maker's screens in order; they move between versions, so the app info catches the rest. */
    private fun openVendorSettings() {
        for (target in VendorSettings.targets(Vendor.of(Build.MANUFACTURER))) {
            try {
                startActivity(target.intent())
                if (target.list != null) putOff(Hold.MAKER)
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
        outState.putBoolean(CHOOSING, choosing.value)
        link.value?.let(outState::putPairingLink)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        intent.pairingLink()?.let(::ask)
    }

    override fun onResume() {
        super.onResume()
        refreshPermissions()
        lifecycleScope.launch {
            app.appState.dropOrphanedPairing()
            val status = app.appState.status.first()
            if (!status.paired) return@launch
            // Read before the sync on opening can move it.
            pausedHours.value = Background.pausedHours(status.lastSuccessAt, status.lastRunAt, System.currentTimeMillis())
            // Re-enqueue in case an update or a force stop dropped the schedule,
            // and use the moment in front for a sync.
            SyncWorker.schedulePeriodic(this@MainActivity)
            // Behind the Health Connect gate the screen already says what is wrong.
            if (permissions.value.readiness == Readiness.READY) SyncWorker.syncOnOpen(this@MainActivity)
            // Not in between what the user reads about the data and Health Connect's dialog.
            if (status.agreed && !choosing.value) askForNotificationsOnce()
        }
    }

    /** Problems only the user can fix arrive as a notification, so ask once after pairing. */
    private suspend fun askForNotificationsOnce() {
        // Before Android 13 notifications need no runtime permission.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) {
            app.appState.notificationsAllowed()
            return
        }
        if (app.appState.firstNotificationAsk()) requestNotifications.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun refreshPermissions() {
        val unrestricted = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
        val restricted = getSystemService(ActivityManager::class.java).isBackgroundRestricted
        val vendorFix = VendorSettings.fix(Vendor.of(Build.MANUFACTURER), ::installed)
        val readiness = HealthConnectGate.check(this)
        val usageAccess = UsageAccess.granted(this)
        // Hibernation came with Android 12; the switch for it is in the app info.
        val hibernates = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !packageManager.isAutoRevokeWhitelisted()
        if (readiness != Readiness.READY) {
            permissions.value = PermissionSummary(
                readiness = readiness,
                usageAccess = usageAccess,
                batteryUnrestricted = unrestricted,
                backgroundRestricted = restricted,
                vendorFix = vendorFix,
                hibernates = hibernates,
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
            hibernates = hibernates,
        )
        lifecycleScope.launch {
            val client = HealthConnectClient.getOrCreate(this@MainActivity)
            val granted = client.permissionController.getGrantedPermissions()
            // Only the types this phone's Health Connect has, the server takes
            // and the user left on, so the count can reach its total.
            val available = RecordKinds.all.filter { RecordKinds.isAvailable(it, client.features) }
            val status = app.appState.status.first()
            val kinds = RecordKinds.chosen(status.usefulTypes, status.groupsOff).filter { it in available }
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
                hibernates = hibernates,
                checked = true,
                granted = granted,
                available = available,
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
private const val CHOOSING = "choosing"
private const val LINK_SERVER = "link_server"
private const val LINK_CODE = "link_code"

/** Nobody reads and answers Health Connect's screen in less. */
private const val REQUEST_SHOWN_MS = 1_000L

/** The pairing link this intent brings, unless Android only replays it from the recent apps. */
internal fun Intent.pairingLink(): PairingLink? =
    if (flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0) null else dataString?.let(PairingLink::parse)

internal fun Bundle.putPairingLink(link: PairingLink) {
    putString(LINK_SERVER, link.server)
    putString(LINK_CODE, link.code)
}

internal fun Bundle.pairingLink(): PairingLink? {
    val server = getString(LINK_SERVER) ?: return null
    return PairingLink(server, getString(LINK_CODE) ?: return null)
}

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
    /** Android hibernates the app when nobody opens it for months. */
    val hibernates: Boolean = false,
    /** Health Connect has been asked; before that the counts above are only a start. */
    val checked: Boolean = false,
    /** Everything Health Connect has granted, by permission. */
    val granted: Set<String> = emptySet(),
    /** The types this phone's Health Connect has. */
    val available: List<RecordKind> = RecordKinds.all,
) {
    /** What the user can pick from, for a server that has use for the types named in [useful]. */
    fun offered(useful: Set<String>): List<RecordKind> = RecordKinds.chosen(useful, off = emptySet()).filter { it in available }
}
