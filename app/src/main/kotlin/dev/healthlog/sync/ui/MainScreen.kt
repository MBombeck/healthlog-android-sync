package dev.healthlog.sync.ui

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.healthlog.sync.BuildConfig
import dev.healthlog.sync.R
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.api.hostLabel
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.HealthConnectGate
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.ImportProgress
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.RunLog
import dev.healthlog.sync.sync.SkipGroup
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.Work
import dev.healthlog.sync.ui.theme.Announced
import dev.healthlog.sync.ui.theme.ButtonPair
import dev.healthlog.sync.ui.theme.CardTitle
import dev.healthlog.sync.ui.theme.Field
import dev.healthlog.sync.ui.theme.HL
import dev.healthlog.sync.ui.theme.HLCard
import dev.healthlog.sync.ui.theme.NavRow
import dev.healthlog.sync.ui.theme.Page
import dev.healthlog.sync.ui.theme.PageHeader
import dev.healthlog.sync.ui.theme.PrimaryButton
import dev.healthlog.sync.ui.theme.Progress
import dev.healthlog.sync.ui.theme.QrGlyph
import dev.healthlog.sync.ui.theme.RowGroup
import dev.healthlog.sync.ui.theme.SecondaryButton
import dev.healthlog.sync.ui.theme.Space
import dev.healthlog.sync.ui.theme.SwitchRow
import dev.healthlog.sync.ui.theme.Tick
import dev.healthlog.sync.ui.theme.Tone
import dev.healthlog.sync.ui.theme.ValueRow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.text.Collator
import java.text.NumberFormat
import java.time.ZoneId

/** Everything the screens can ask the activity to do. */
data class MainActions(
    val onSyncNow: () -> Unit = {},
    /** Opens the screen that says what goes where and lets the user pick, see [DataContent]. */
    val onChooseData: () -> Unit = {},
    /** The user went on from there to Health Connect, with these groups switched on. */
    val onData: (Set<DataGroup>) -> Unit = {},
    /** The user left that screen, which decides nothing. */
    val onDataBack: () -> Unit = {},
    /** A button on the background card. */
    val onFix: (Fix) -> Unit = {},
    val onWifiOnly: (Boolean) -> Unit = {},
    /** Opens the system's usage access list. */
    val onUsageAccess: () -> Unit = {},
    val onScreenTimeApps: (Boolean) -> Unit = {},
    /** Opens Health Connect's dialog for the GPS tracks of workouts. */
    val onRoutes: () -> Unit = {},
    val onInstallHealthConnect: () -> Unit = {},
    val onHealthConnectSettings: () -> Unit = {},
    val onPrivacy: () -> Unit = {},
    val onHistory: () -> Unit = {},
    val onDisconnect: () -> Unit = {},
    /** Puts a background hint off that nothing depends on yet. */
    val onLater: (Hold) -> Unit = {},
    /** The pairing link is not wanted. */
    val onDropLink: () -> Unit = {},
)

@Composable
fun MainScreen(
    status: Flow<Status>,
    work: Flow<Work>,
    net: Flow<Net>,
    importProgress: Flow<List<TypeProgress>>,
    openRoutes: Flow<List<String>>,
    pairingLink: StateFlow<PairingLink?>,
    permissions: StateFlow<PermissionSummary>,
    pausedHours: StateFlow<Int?>,
    attempt: StateFlow<SyncApp.PairAttempt?>,
    choosing: StateFlow<Boolean>,
    offerProblem: StateFlow<String?>,
    onPair: (String, String) -> Unit,
    actions: MainActions,
) {
    val current by status.collectAsStateWithLifecycle(initialValue = null)
    val held by permissions.collectAsStateWithLifecycle()
    val runs by work.collectAsStateWithLifecycle(initialValue = Work())
    val network by net.collectAsStateWithLifecycle(initialValue = Net())
    val link by pairingLink.collectAsStateWithLifecycle()
    val importRows by importProgress.collectAsStateWithLifecycle(initialValue = emptyList())
    val routes by openRoutes.collectAsStateWithLifecycle(initialValue = emptyList())
    val paused by pausedHours.collectAsStateWithLifecycle()
    val pairing by attempt.collectAsStateWithLifecycle()
    val choice by choosing.collectAsStateWithLifecycle()
    val problem by offerProblem.collectAsStateWithLifecycle()
    val s = current
    // The times on the screen are relative, so they move while it is open.
    val now by produceState(System.currentTimeMillis(), s) {
        while (true) {
            value = System.currentTimeMillis()
            delay(DateUtils.MINUTE_IN_MILLIS)
        }
    }
    val perms = if (s == null) held else held.counted(s)
    when {
        s == null -> Page {}
        // Without a Health Connect that can read in the background and the
        // full history, the app does nothing else, paired or not.
        perms.readiness != Readiness.READY -> HealthConnectGateContent(perms.readiness, s.paired, actions)
        // A pairing link that came in meanwhile is the more urgent question.
        s.paired && choice && link == null -> {
            BackHandler(onBack = actions.onDataBack)
            val offered = s.usefulTypes?.let { perms.offered(it) }
            DataContent(
                host = s.server?.let(::hostOf).orEmpty(),
                offered = offered,
                preset = RecordKinds.preset(offered.orEmpty(), s.groupsOff, perms.granted),
                problem = problem,
                onContinue = actions.onData,
                onRetry = actions.onChooseData,
                onPrivacy = actions.onPrivacy,
            )
        }
        s.paired -> StatusContent(
            s, perms, actions,
            work = runs, net = network, importRows = importRows, openRoutes = routes.size, pausedHours = paused, now = now,
            top = { link?.let { LinkRoute(it, replaces = s.server, pairing, onPair, actions.onDropLink) } },
        )
        else -> PairingRoute(s.lastError, link, pairing, onPair, actions)
    }
}

@Composable
private fun PairingRoute(
    notice: String?,
    link: PairingLink?,
    attempt: SyncApp.PairAttempt?,
    onPair: (String, String) -> Unit,
    actions: MainActions,
) {
    if (link != null) {
        PairingPage(notice, actions.onPrivacy) { LinkRoute(link, replaces = null, attempt, onPair, actions.onDropLink) }
        return
    }
    var server by rememberSaveable { mutableStateOf("") }
    var code by rememberSaveable { mutableStateOf("") }

    PairingContent(
        server = server,
        code = code,
        onServer = { server = it },
        onCode = { code = it },
        busy = attempt?.atWork == true,
        problem = attempt?.problem(server, code),
        notice = notice,
        onConnect = { onPair(server, code) },
        onPrivacy = actions.onPrivacy,
    )
}

/**
 * A pairing link came in. Any web page can open one, so nothing happens until
 * the user has seen which server it names; [replaces] is the one the phone is
 * connected to now, which stays until the new one has accepted. While an
 * [attempt] is at work, of this link or another, the card can only wait: the
 * server may have accepted already.
 */
@Composable
private fun LinkRoute(
    link: PairingLink,
    replaces: String?,
    attempt: SyncApp.PairAttempt?,
    onPair: (String, String) -> Unit,
    onDrop: () -> Unit,
) = LinkCard(
    server = link.server,
    replaces = replaces,
    busy = attempt?.atWork == true,
    problem = attempt?.problem(link.server, link.code),
    onConnect = { onPair(link.server, link.code) },
    onDrop = onDrop,
)

/** Names the server a link leads to, as the app reads the address and not as it is written. */
@Composable
fun LinkCard(
    server: String,
    replaces: String?,
    busy: Boolean,
    problem: SyncApp.PairResult?,
    onConnect: () -> Unit,
    onDrop: () -> Unit,
) {
    val host = remember(server) { HealthLogApi.parseServer(server, allowHttp = BuildConfig.DEBUG)?.hostLabel() }
    HLCard {
        if (host == null) {
            PairProblem(SyncApp.PairResult.InvalidServer)
            SecondaryButton(stringResource(R.string.cancel), onDrop)
        } else {
            CardTitle(stringResource(R.string.pair_link_title))
            Text(host, style = MaterialTheme.typography.titleMedium, color = HL.colors.ink)
            Text(
                when (val old = replaces?.let(::hostOf)) {
                    null -> stringResource(R.string.pair_link_text)
                    // The code may be from another account there, and only the server knows.
                    host -> stringResource(R.string.pair_link_same_server)
                    else -> stringResource(R.string.pair_link_text) + " " + stringResource(R.string.pair_link_replaces, old)
                },
                style = MaterialTheme.typography.bodyLarge,
                color = HL.colors.textSecondary,
            )
            problem?.let { PairProblem(it) }
            ButtonPair(
                secondary = stringResource(R.string.cancel),
                onSecondary = onDrop,
                primary = stringResource(R.string.pair_button),
                onPrimary = onConnect,
                enabled = !busy,
            )
        }
    }
}

/** The frame of every pairing page. */
@Composable
fun PairingPage(notice: String?, onPrivacy: () -> Unit, content: @Composable () -> Unit) {
    Page {
        PageHeader(stringResource(R.string.app_name), stringResource(R.string.pair_subtitle))
        if (notice != null) {
            HLCard { CardTitle(stringResource(errorTitle(notice)), stringResource(errorText(notice)), errorTone(notice)) }
        }
        content()
        RowGroup({ NavRow(stringResource(R.string.privacy), onPrivacy) })
    }
}

/** Pairing: scan the code HealthLog shows, or type address and code. */
@Composable
fun PairingContent(
    server: String,
    code: String,
    onServer: (String) -> Unit,
    onCode: (String) -> Unit,
    busy: Boolean,
    problem: SyncApp.PairResult?,
    notice: String?,
    onConnect: () -> Unit,
    onPrivacy: () -> Unit,
) {
    PairingPage(notice, onPrivacy) {
        HLCard {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Space.lg)) {
                QrGlyph()
                CardTitle(stringResource(R.string.pair_scan_title), stringResource(R.string.pair_scan_text))
            }
        }
        HLCard {
            CardTitle(stringResource(R.string.pair_manual_title))
            Field(
                value = server,
                onValueChange = onServer,
                label = stringResource(R.string.pair_server),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
            )
            Field(
                value = code,
                onValueChange = onCode,
                label = stringResource(R.string.pair_code),
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Ascii, autoCorrectEnabled = false),
            )
            problem?.let { PairProblem(it) }
            PrimaryButton(
                stringResource(R.string.pair_button),
                onClick = onConnect,
                enabled = !busy && server.isNotBlank() && code.isNotBlank(),
            )
        }
    }
}

@Composable
private fun PairProblem(p: SyncApp.PairResult) = Announced {
    when (p) {
        SyncApp.PairResult.Ok -> Unit
        SyncApp.PairResult.InvalidServer ->
            CardTitle(stringResource(R.string.pair_invalid_server_title), stringResource(R.string.pair_invalid_server), Tone.Error)
        SyncApp.PairResult.NotSupported ->
            CardTitle(stringResource(R.string.pair_not_supported_title), stringResource(R.string.pair_not_supported), Tone.Error)
        SyncApp.PairResult.CodeInvalid ->
            CardTitle(stringResource(R.string.pair_code_invalid_title), stringResource(R.string.pair_code_invalid), Tone.Error)
        is SyncApp.PairResult.NoConnection ->
            CardTitle(stringResource(pairErrorTitle(p.code)), stringResource(pairErrorText(p.code)), Tone.Error)
        is SyncApp.PairResult.ServerError ->
            CardTitle(stringResource(R.string.pair_failed_title), stringResource(R.string.pair_server_error, p.status), Tone.Error)
        SyncApp.PairResult.Failed ->
            CardTitle(stringResource(R.string.pair_failed_title), stringResource(R.string.pair_failed), Tone.Error)
    }
}

/** While pairing and while choosing the data nothing is tried again by itself, so these say what to do where the status card says "on its own". */
private fun pairErrorTitle(code: String): Int =
    if (code == SyncError.OFFLINE) R.string.pair_offline_title else errorTitle(code)

internal fun pairErrorText(code: String): Int = when (code) {
    SyncError.OFFLINE -> R.string.pair_offline
    SyncError.SERVER_UNREACHABLE -> R.string.pair_unreachable
    else -> errorText(code)
}

/**
 * The blocking screen in front of everything when Health Connect is missing,
 * too old, or lacks background or history reads. [confirmDisconnect] is there
 * for previews and screenshots.
 */
@Composable
fun HealthConnectGateContent(
    readiness: Readiness,
    paired: Boolean,
    actions: MainActions,
    confirmDisconnect: Boolean = false,
) {
    var confirm by rememberSaveable { mutableStateOf(confirmDisconnect) }
    val code = HealthConnectGate.errorCode(readiness) ?: return
    Page {
        PageHeader(stringResource(R.string.app_name), null)
        HLCard {
            CardTitle(stringResource(errorTitle(code)), stringResource(errorText(code)), Tone.Error)
            when (readiness) {
                Readiness.INSTALL_OR_UPDATE -> PrimaryButton(stringResource(R.string.hc_open), actions.onInstallHealthConnect)
                Readiness.FEATURES_MISSING -> PrimaryButton(stringResource(R.string.hc_update), actions.onInstallHealthConnect)
                else -> Unit
            }
        }
        if (paired) {
            RowGroup(
                { NavRow(stringResource(R.string.privacy), actions.onPrivacy) },
                { NavRow(stringResource(R.string.disconnect), { confirm = true }) },
            )
        } else {
            RowGroup({ NavRow(stringResource(R.string.privacy), actions.onPrivacy) })
        }
    }
    if (confirm) {
        DisconnectDialog(onDismiss = { confirm = false }, onConfirm = { confirm = false; actions.onDisconnect() })
    }
}

/**
 * The paired phone: how the sync stands, what it may read, and the settings.
 * [work] and [net] are what the sync is doing and what it has to do it with,
 * see [Standing]. [importRows] is the per-type list of the first import, see
 * [ImportProgress]. [openRoutes] is how many workouts have a GPS track Health
 * Connect still holds back. [pausedHours] is how long the app had not synced
 * when it was opened, see [Background.pausedHours]. [top] comes before the
 * status, for a question that is open. [now] and [confirmDisconnect] are there
 * for previews and screenshots.
 */
@Composable
fun StatusContent(
    s: Status,
    perms: PermissionSummary,
    actions: MainActions,
    work: Work = Work(),
    net: Net = Net(),
    importRows: List<TypeProgress> = emptyList(),
    openRoutes: Int = 0,
    pausedHours: Int? = null,
    now: Long = System.currentTimeMillis(),
    confirmDisconnect: Boolean = false,
    top: @Composable () -> Unit = {},
) {
    var confirm by rememberSaveable { mutableStateOf(confirmDisconnect) }
    val standing = Standing.of(s, perms, work, net)
    val background = Background.card(
        exempt = perms.batteryUnrestricted,
        bucket = s.standbyBucket,
        restricted = perms.backgroundRestricted,
        // A pause the status already explains needs no second reason, only lost
        // permissions do, and one that ended with a sync since is over.
        pausedHours = pausedHours.takeIf {
            (standing.calm || standing.accessLost) && Background.pausedHours(s.lastSuccessAt, lastRunAt = null, now) != null
        },
        directDialog = BatteryExemption.DIRECT_DIALOG,
        vendor = perms.vendorFix,
        hibernates = perms.hibernates,
        putOff = s.putOff,
        accessLost = standing.accessLost,
    )
    Page {
        PageHeader(stringResource(R.string.app_name), s.server?.let(::hostOf))
        top()
        StatusCard(s, standing, actions, importRows, now)
        background?.let { BackgroundCardView(it, actions) }
        // Only while the first import runs; once every type is in, the list is empty.
        if (s.backfillPending && importRows.isNotEmpty()) ImportCard(importRows)
        AccessCard(perms, actions, asked = standing.asksForAccess, agreed = s.agreed)
        // Once allowed, a run with the app open brings them all; while one is at
        // work nothing says yet that a track is held back.
        if (s.routesWanted && openRoutes > 0 && !perms.routes && !work.running) RoutesCard(openRoutes, actions)
        if (s.screenTimeWanted) ScreenTimeCard(perms.usageAccess, s.screenTimeApps, actions)
        RowGroup(
            { SwitchRow(stringResource(R.string.wifi_only), s.wifiOnly, actions.onWifiOnly) },
            { NavRow(stringResource(R.string.history), actions.onHistory) },
            { NavRow(stringResource(R.string.privacy), actions.onPrivacy) },
            { NavRow(stringResource(R.string.disconnect), { confirm = true }) },
        )
        VersionLine()
    }
    if (confirm) {
        DisconnectDialog(onDismiss = { confirm = false }, onConfirm = { confirm = false; actions.onDisconnect() })
    }
}

@Composable
private fun StatusCard(s: Status, standing: Standing, actions: MainActions, importRows: List<TypeProgress>, now: Long) {
    HLCard {
        when (standing) {
            is Standing.Problem -> {
                val code = standing.code
                CardTitle(stringResource(errorTitle(code)), stringResource(errorText(code)), errorTone(code))
            }
            Standing.ChooseData -> CardTitle(stringResource(R.string.status_choose_data))
            Standing.Running -> CardTitle(
                stringResource(R.string.status_running),
                stringResource(if (s.backfillPending) R.string.status_backfill_text else R.string.status_running_text),
            )
            Standing.Starting -> CardTitle(stringResource(R.string.status_starting))
            Standing.Paused -> CardTitle(stringResource(R.string.status_paused), stringResource(R.string.status_paused_text))
            Standing.WaitsForNetwork -> CardTitle(stringResource(R.string.error_offline_title), stringResource(R.string.error_offline))
            Standing.WaitsForWifi -> CardTitle(stringResource(R.string.status_waits_wifi), stringResource(R.string.status_waits_wifi_text))
            is Standing.Retries -> CardTitle(
                stringResource(R.string.status_retry),
                // Below a minute the time would read "now", which a next try is not.
                standing.at?.takeIf { it - now >= DateUtils.MINUTE_IN_MILLIS }?.let {
                    stringResource(R.string.status_retry_at, relativeTime(it, now))
                } ?: stringResource(R.string.error_offline),
            )
            Standing.Idle -> when {
                s.lastSuccessAt == null -> CardTitle(stringResource(R.string.status_never), stringResource(R.string.status_never_text))
                s.backfillPending -> CardTitle(stringResource(R.string.status_backfill), stringResource(R.string.status_backfill_text))
                else -> CardTitle(
                    stringResource(R.string.status_synced),
                    relativeTime(s.lastSuccessAt, now),
                )
            }
        }
        // The total is only known once a run has been through the types, also
        // during the very first one, which has no last success yet.
        if (s.backfillPending && s.backfillTotal > 0) {
            // By how far back each type has been read: the types take turns, so
            // most of them are done only at the very end.
            Progress(if (importRows.isEmpty()) s.backfillDone.toFloat() / s.backfillTotal else importRows.map { it.read }.average().toFloat())
            Text(
                stringResource(R.string.status_backfill_progress, s.backfillDone, s.backfillTotal),
                style = MaterialTheme.typography.bodyLarge,
                color = HL.colors.textSecondary,
            )
        }
        // How old the data on the server is, where the title doesn't say it.
        val lastSync = s.lastSuccessAt
        val ageMatters = when (standing) {
            is Standing.Problem -> standing.code in SyncError.transient
            Standing.Idle, Standing.Paused -> s.backfillPending
            else -> !standing.calm
        }
        if (lastSync != null && ageMatters) {
            Text(
                stringResource(R.string.status_last_sync, relativeTime(lastSync, now)),
                style = MaterialTheme.typography.bodyLarge,
                color = HL.colors.textSecondary,
            )
        }
        // A run that found nothing new is a check, not a stop: say when data last moved.
        val lastData = s.lastDataAt
        if (standing == Standing.Idle && !s.backfillPending && s.lastSent == 0 && lastData != null) {
            Text(
                stringResource(R.string.status_last_data, relativeTime(lastData, now)),
                style = MaterialTheme.typography.bodyLarge,
                color = HL.colors.textSecondary,
            )
        }
        if (standing.calm) {
            RunLog.quiet(s.sources, now, ZoneId.systemDefault()).take(2).forEach { (pkg, at) ->
                Text(
                    stringResource(
                        R.string.status_source_quiet,
                        appLabel(pkg),
                        relativeTime(at, now, DateUtils.DAY_IN_MILLIS),
                    ),
                    style = MaterialTheme.typography.bodyLarge,
                    color = HL.colors.textSecondary,
                )
            }
        }
        if (standing.calm && s.lastDropped > 0) {
            Text(
                pluralStringResource(R.plurals.dropped, s.lastDropped, s.lastDropped),
                style = MaterialTheme.typography.bodyLarge,
                color = HL.colors.textSecondary,
            )
        }
        val way = when {
            standing is Standing.Problem -> wayOut(standing.code)
            standing.asksForAccess -> Way.PERMISSIONS
            else -> Way.SYNC
        }
        when (way) {
            Way.RECONNECT -> PrimaryButton(stringResource(R.string.reconnect), actions.onDisconnect)
            Way.GET_HEALTH_CONNECT -> PrimaryButton(stringResource(R.string.hc_open), actions.onInstallHealthConnect)
            Way.UPDATE_HEALTH_CONNECT -> PrimaryButton(stringResource(R.string.hc_update), actions.onInstallHealthConnect)
            Way.PERMISSIONS -> PrimaryButton(stringResource(R.string.permissions_open), actions.onChooseData)
            Way.SYNC -> PrimaryButton(stringResource(R.string.sync_now), actions.onSyncNow, enabled = standing != Standing.Running)
            null -> Unit
        }
    }
}

/** Why the app may not get to run, and the one or two ways out. */
@Composable
private fun BackgroundCardView(card: BackgroundCard, actions: MainActions) {
    val hours = card.pausedHours
    val title = when {
        hours == null -> stringResource(holdTitle(card.hold))
        hours < 48 -> pluralStringResource(R.plurals.paused_hours, hours, hours)
        else -> pluralStringResource(R.plurals.paused_days, hours / 24, hours / 24)
    }
    val text = holdText(card.hold) ?: vendorText(card.primary)
    val tone = if (hours != null || card.hold >= Hold.RARE) Tone.Warning else Tone.Neutral
    HLCard {
        CardTitle(title, text?.let { stringResource(it) }, tone)
        val secondary = card.secondary
        when {
            card.canWait -> ButtonPair(
                secondary = stringResource(R.string.later),
                onSecondary = { actions.onLater(card.hold) },
                primary = stringResource(fixLabel(card.primary)),
                onPrimary = { actions.onFix(card.primary) },
            )
            secondary == null -> PrimaryButton(stringResource(fixLabel(card.primary)), { actions.onFix(card.primary) })
            else -> ButtonPair(
                secondary = stringResource(fixLabel(secondary)),
                onSecondary = { actions.onFix(secondary) },
                primary = stringResource(fixLabel(card.primary)),
                onPrimary = { actions.onFix(card.primary) },
            )
        }
    }
}

private fun holdTitle(hold: Hold): Int = when (hold) {
    Hold.BLOCKED -> R.string.hold_blocked_title
    Hold.RARE -> R.string.hold_rare_title
    Hold.MAKER -> R.string.hold_samsung_title
    Hold.UNUSED -> R.string.hold_unused_title
    else -> R.string.battery_title
}

private fun holdText(hold: Hold): Int? = when (hold) {
    Hold.BLOCKED -> R.string.hold_blocked
    Hold.RARE -> R.string.hold_rare
    Hold.OPTIMISED -> R.string.battery_hint
    Hold.MAKER -> R.string.hold_samsung
    Hold.UNUSED -> R.string.hold_unused
    Hold.NONE -> null
}

/** Only when Android lets the app run and the maker's limits are the likely cause. */
private fun vendorText(primary: Fix): Int? = when (primary) {
    Fix.AUTOSTART -> R.string.vendor_xiaomi
    else -> null
}

private fun fixLabel(fix: Fix): Int = when (fix) {
    Fix.ALLOW -> R.string.fix_allow
    Fix.BATTERY_SETTINGS -> R.string.battery_open
    Fix.APP_INFO -> R.string.fix_app_info
    Fix.NEVER_SLEEPING -> R.string.fix_never_sleeping
    Fix.AUTOSTART -> R.string.fix_autostart
    Fix.MAKER_TIPS -> R.string.battery_vendor_help
}

/**
 * One line per data type: its name, how many entries the server holds (and a
 * tick once its history is in), and below, only when there are any, the
 * entries the server did not store with their reasons. Read out as "Weight,
 * 12 stored, done, skipped: 719 already there". A type whose import began
 * before the app counted the server's answers shows what was sent instead.
 */
@Composable
internal fun ImportCard(rows: List<TypeProgress>, title: Int = R.string.import_title) {
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val collator = remember(locale) { Collator.getInstance(locale) }
    val labelled = rows.map { (typeName(it.type)?.let { id -> stringResource(id) } ?: it.type) to it }
        .sortedWith(compareBy(collator) { it.first })
    val done = stringResource(R.string.import_done)
    HLCard {
        CardTitle(stringResource(title))
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            labelled.forEach { (label, row) ->
                val stored = row.stored
                val count = numbers.format(stored ?: row.sent)
                val amount = if (stored != null) {
                    stringResource(R.string.import_stored, count)
                } else {
                    pluralStringResource(R.plurals.import_sent, row.sent.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(), count)
                }
                val skipped = if (stored != null) skippedLine(row.skipped, numbers) else null
                val partial = partialLine(row.partial, numbers)
                val spoken = listOfNotNull(
                    label,
                    amount.takeIf { stored != null || !row.done },
                    done.takeIf { row.done },
                    partial,
                    skipped,
                ).joinToString(", ")
                Column(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(min = 28.dp)
                        .clearAndSetSemantics { contentDescription = spoken },
                    verticalArrangement = Arrangement.Center,
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(Space.xs), verticalAlignment = Alignment.CenterVertically) {
                        Text(label, style = MaterialTheme.typography.bodyLarge, color = HL.colors.textPrimary, modifier = Modifier.weight(1f))
                        if (stored != null || !row.done) {
                            Text(
                                if (stored != null) amount else count,
                                style = MaterialTheme.typography.bodyLarge,
                                color = HL.colors.textSecondary,
                            )
                        }
                        if (row.done) Tick(HL.colors.textSecondary)
                    }
                    listOfNotNull(partial, skipped).forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = HL.colors.textSecondary) }
                }
            }
        }
    }
}

/** "3 partly stored", or null when nothing was. */
@Composable
internal fun partialLine(partial: Long, numbers: NumberFormat): String? =
    if (partial > 0) stringResource(R.string.import_partial, numbers.format(partial)) else null

/** "Skipped: 719 already there, 3 not usable", or null when nothing was skipped. */
@Composable
internal fun skippedLine(skipped: Map<String, Long>, numbers: NumberFormat): String? {
    val parts = SkipGroup.summary(skipped).map { (group, n) -> stringResource(skipText(group), numbers.format(n)) }
    if (parts.isEmpty()) return null
    return stringResource(R.string.import_skipped, parts.joinToString(", "))
}

private fun skipText(group: SkipGroup): Int = when (group) {
    SkipGroup.ALREADY_THERE -> R.string.skip_already_there
    SkipGroup.DELETED_IN_HEALTHLOG -> R.string.skip_deleted
    SkipGroup.SWITCHED_OFF -> R.string.skip_switched_off
    SkipGroup.DIRECT_INTEGRATION -> R.string.skip_direct_integration
    SkipGroup.NOT_USABLE -> R.string.skip_not_usable
    SkipGroup.NOT_SAVED -> R.string.skip_not_saved
    SkipGroup.OTHER -> R.string.skip_other
}

/**
 * What the app may read. [asked]: the status card above already asks for more,
 * so this one does not ask again. Health Connect's own settings are offered
 * once the user has [agreed]: they say nothing about where the data goes.
 */
@Composable
private fun AccessCard(p: PermissionSummary, actions: MainActions, asked: Boolean, agreed: Boolean) {
    val complete = p.grantedTypes == p.totalTypes && p.background && p.history
    val on = stringResource(R.string.on)
    val off = stringResource(R.string.off)
    HLCard {
        CardTitle(stringResource(R.string.access_title))
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            ValueRow(
                stringResource(R.string.access_types),
                stringResource(R.string.access_types_value, p.grantedTypes, p.totalTypes),
                if (p.grantedTypes == 0) Tone.Error else Tone.Neutral,
            )
            ValueRow(stringResource(R.string.access_background), if (p.background) on else off, if (p.background) Tone.Neutral else Tone.Warning)
            ValueRow(stringResource(R.string.access_history), if (p.history) on else off)
        }
        val hint = when {
            asked -> null
            p.grantedTypes == 0 -> R.string.access_hint_none
            !p.background -> R.string.access_hint_background
            !p.history -> R.string.access_hint_history
            else -> null
        }
        hint?.let { Text(stringResource(it), style = MaterialTheme.typography.bodyLarge, color = HL.colors.textSecondary) }
        // Choosing the groups leads to the permission request. Single types
        // are taken back in Health Connect's settings, because a request for
        // what is already granted returns without showing anything, and after
        // two refusals Health Connect stops showing the request at all.
        when {
            asked -> Unit
            complete -> SecondaryButton(stringResource(R.string.permissions_open), actions.onChooseData)
            else -> PrimaryButton(stringResource(R.string.permissions_open), actions.onChooseData)
        }
        if (agreed) SecondaryButton(stringResource(R.string.hc_settings), actions.onHealthConnectSettings)
    }
}

/** Health Connect hands a GPS track over only with the user's consent, given in its own dialog. */
@Composable
private fun RoutesCard(open: Int, actions: MainActions) {
    HLCard {
        CardTitle(stringResource(R.string.routes_title), pluralStringResource(R.plurals.routes_open, open, open))
        PrimaryButton(stringResource(R.string.fix_allow), actions.onRoutes)
    }
}

/**
 * Screen time is the user's choice: off until usage access is allowed in the
 * system settings, and app names only with their own switch. Shown only when
 * the server takes it.
 */
@Composable
private fun ScreenTimeCard(granted: Boolean, apps: Boolean, actions: MainActions) {
    HLCard {
        val text = when {
            !granted -> R.string.screen_time_off
            apps -> R.string.screen_time_on_apps
            else -> R.string.screen_time_on
        }
        CardTitle(stringResource(R.string.screen_time_title), stringResource(text))
        if (granted) {
            SwitchRow(stringResource(R.string.screen_time_apps), apps, actions.onScreenTimeApps)
            SecondaryButton(stringResource(R.string.screen_time_settings), actions.onUsageAccess)
        } else {
            PrimaryButton(stringResource(R.string.screen_time_allow), actions.onUsageAccess)
        }
    }
}

/** Disconnecting asks once. Cancel and confirm are the only ways out; there is no close button. */
@Composable
fun DisconnectDialog(onDismiss: () -> Unit, onConfirm: () -> Unit) {
    Dialog(onDismissRequest = onDismiss, properties = DialogProperties(usePlatformDefaultWidth = false)) {
        Column(
            Modifier
                .padding(horizontal = 28.dp)
                .widthIn(max = 420.dp)
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(HL.colors.card)
                .padding(Space.gutter),
            verticalArrangement = Arrangement.spacedBy(Space.gutter),
        ) {
            CardTitle(stringResource(R.string.disconnect_title), stringResource(R.string.disconnect_confirm))
            ButtonPair(
                secondary = stringResource(R.string.cancel),
                onSecondary = onDismiss,
                primary = stringResource(R.string.disconnect_action),
                onPrimary = onConfirm,
            )
        }
    }
}

private fun hostOf(server: String): String = server.toHttpUrlOrNull()?.hostLabel() ?: server

/** The name an app shows on the phone, or its package name when the phone does not say. */
@Composable
internal fun appLabel(pkg: String): String {
    val pm = LocalContext.current.packageManager
    return remember(pkg) {
        runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
    }
}

/** "HealthLog Sync 0.4.1", for a report that says which build it came from. */
@Composable
private fun VersionLine() {
    Text(
        stringResource(R.string.version_line, BuildConfig.VERSION_NAME),
        style = MaterialTheme.typography.bodySmall,
        color = HL.colors.textSecondary,
        modifier = Modifier.fillMaxWidth().padding(horizontal = Space.lg),
    )
}
