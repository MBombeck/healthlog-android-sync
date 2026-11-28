package dev.healthlog.sync.ui

import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResultLauncher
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
            // Every app start is a chance to sync while the app is in front.
            if (app.appState.status.first().paired) SyncWorker.syncNow(this@MainActivity)
        }
    }

    private fun refreshPermissions() {
        if (HealthConnectClient.getSdkStatus(this) != HealthConnectClient.SDK_AVAILABLE) {
            permissions.value = PermissionSummary(available = false)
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
)
