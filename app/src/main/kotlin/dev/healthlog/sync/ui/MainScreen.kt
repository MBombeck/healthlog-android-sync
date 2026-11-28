package dev.healthlog.sync.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import dev.healthlog.sync.R
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.api.PairingLink
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.util.Date

@Composable
fun MainScreen(
    status: Flow<Status>,
    pairingLink: StateFlow<PairingLink?>,
    permissions: StateFlow<PermissionSummary>,
    onPair: suspend (String, String) -> SyncApp.PairResult,
    onSyncNow: () -> Unit,
    onPermissions: () -> Unit,
    onBattery: () -> Unit,
    onBatteryHelp: () -> Unit,
    onPrivacy: () -> Unit,
    onDisconnect: () -> Unit,
) {
    val current by status.collectAsState(initial = null)
    val perms by permissions.collectAsState()
    Scaffold { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .padding(horizontal = 20.dp, vertical = 16.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(16.dp),
        ) {
            Text(stringResource(R.string.app_name), style = MaterialTheme.typography.headlineSmall)
            val s = current ?: return@Column
            if (!perms.available) {
                Text(stringResource(R.string.error_health_connect_unavailable), color = MaterialTheme.colorScheme.error)
            }
            if (s.paired) {
                StatusCard(s)
                PermissionsCard(perms, onPermissions, onBattery, onBatteryHelp)
                Button(onClick = onSyncNow, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.sync_now))
                }
                DisconnectButton(onDisconnect)
            } else {
                s.lastError?.let { Text(stringResource(errorText(it)), color = MaterialTheme.colorScheme.error) }
                PairingForm(pairingLink, onPair)
                PermissionsCard(perms, onPermissions, onBattery, onBatteryHelp)
            }
            TextButton(onClick = onPrivacy) { Text(stringResource(R.string.privacy)) }
        }
    }
}

@Composable
private fun StatusCard(s: Status) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.connected_to, s.server.orEmpty()), style = MaterialTheme.typography.bodyMedium)
            val last = s.lastSuccessAt?.let {
                DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it))
            }
            Text(
                if (last != null) stringResource(R.string.last_sync, last) else stringResource(R.string.never_synced),
                style = MaterialTheme.typography.bodyLarge,
            )
            if (s.lastSuccessAt != null && s.backfillPending) {
                Text(stringResource(R.string.backfill_running), style = MaterialTheme.typography.bodyMedium)
            }
            if (s.lastDropped > 0) {
                Text(pluralStringResource(R.plurals.dropped, s.lastDropped, s.lastDropped), style = MaterialTheme.typography.bodyMedium)
            }
            s.lastError?.let { Text(stringResource(errorText(it)), color = MaterialTheme.colorScheme.error) }
        }
    }
}

@Composable
private fun PermissionsCard(p: PermissionSummary, onPermissions: () -> Unit, onBattery: () -> Unit, onBatteryHelp: () -> Unit) {
    Card(modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(stringResource(R.string.permissions_title), style = MaterialTheme.typography.titleMedium)
            Text(stringResource(R.string.permissions_types, p.grantedTypes, p.totalTypes))
            Text(stringResource(if (p.background) R.string.permission_background_on else R.string.permission_background_off))
            Text(stringResource(if (p.history) R.string.permission_history_on else R.string.permission_history_off))
            Spacer(Modifier.height(4.dp))
            OutlinedButton(onClick = onPermissions, enabled = p.available, modifier = Modifier.fillMaxWidth()) {
                Text(stringResource(R.string.permissions_open))
            }
            if (p.batteryUnrestricted) {
                Text(stringResource(R.string.battery_unrestricted))
            } else {
                Text(stringResource(R.string.battery_hint), style = MaterialTheme.typography.bodySmall)
                OutlinedButton(onClick = onBattery, modifier = Modifier.fillMaxWidth()) {
                    Text(stringResource(R.string.battery_open))
                }
            }
            TextButton(onClick = onBatteryHelp) { Text(stringResource(R.string.battery_vendor_help)) }
        }
    }
}

@Composable
private fun PairingForm(pairingLink: StateFlow<PairingLink?>, onPair: suspend (String, String) -> SyncApp.PairResult) {
    val link by pairingLink.collectAsState()
    var server by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val scope = rememberCoroutineScope()
    val invalidServer = stringResource(R.string.pair_invalid_server)
    val failed = stringResource(R.string.pair_failed)
    val notSupported = stringResource(R.string.pair_not_supported)
    val codeInvalid = stringResource(R.string.pair_code_invalid)

    LaunchedEffect(link) {
        link?.let { server = it.server; code = it.code }
    }

    Text(stringResource(R.string.pair_intro))
    OutlinedTextField(
        value = server,
        onValueChange = { server = it },
        label = { Text(stringResource(R.string.pair_server)) },
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        modifier = Modifier.fillMaxWidth(),
    )
    OutlinedTextField(
        value = code,
        onValueChange = { code = it },
        label = { Text(stringResource(R.string.pair_code)) },
        singleLine = true,
        modifier = Modifier.fillMaxWidth(),
    )
    error?.let { Text(it, color = MaterialTheme.colorScheme.error) }
    Button(
        enabled = !busy && server.isNotBlank() && code.isNotBlank(),
        onClick = {
            busy = true
            error = null
            scope.launch {
                error = when (val r = onPair(server, code)) {
                    SyncApp.PairResult.Ok -> null
                    SyncApp.PairResult.InvalidServer -> invalidServer
                    SyncApp.PairResult.NotSupported -> notSupported
                    SyncApp.PairResult.CodeInvalid -> codeInvalid
                    is SyncApp.PairResult.Failed -> "$failed (${r.reason})"
                }
                busy = false
            }
        },
        modifier = Modifier.fillMaxWidth(),
    ) { Text(stringResource(R.string.pair_button)) }
}

@Composable
private fun DisconnectButton(onDisconnect: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    OutlinedButton(onClick = { confirm = true }, modifier = Modifier.fillMaxWidth()) {
        Text(stringResource(R.string.disconnect))
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text(stringResource(R.string.disconnect)) },
            text = { Text(stringResource(R.string.disconnect_confirm)) },
            confirmButton = {
                TextButton(onClick = { confirm = false; onDisconnect() }) { Text(stringResource(R.string.disconnect)) }
            },
            dismissButton = {
                TextButton(onClick = { confirm = false }) { Text(stringResource(android.R.string.cancel)) }
            },
        )
    }
}
