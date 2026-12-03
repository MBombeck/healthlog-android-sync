package dev.healthlog.sync.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.PreviewLightDark
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.ui.theme.HealthLogTheme

/**
 * Every screen in every state worth seeing, with made-up data. The previews
 * below and the screenshot tests both draw from this list, so the images in
 * docs/screenshots always show what the app shows.
 */
class ScreenSample(val name: String, val content: @Composable () -> Unit) {
    override fun toString() = name
}

object Samples {
    /** A fixed moment, so "4 minutes ago" stays the same in every run. */
    private const val NOW = 1_795_686_060_000L
    private const val SERVER = "https://healthlog.example.org"
    private const val CODE = "hcp_7c41e2b9d05a4f6e8b3c1d9a2e7f4b06"
    private val total = RecordKinds.all.size

    private val synced = Status(
        paired = true,
        server = SERVER,
        lastSuccessAt = NOW - 4 * 60_000,
        lastError = null,
        lastSent = 120,
        backfillPending = false,
    )
    private val granted = PermissionSummary(
        readiness = Readiness.READY,
        grantedTypes = total,
        totalTypes = total,
        background = true,
        history = true,
        batteryUnrestricted = true,
    )

    @Composable
    private fun Pairing(server: String = "", code: String = "", problem: SyncApp.PairResult? = null, notice: String? = null) =
        PairingContent(server, code, {}, {}, busy = false, problem = problem, notice = notice, onConnect = {}, onPrivacy = {})

    @Composable
    private fun Paired(s: Status = synced, p: PermissionSummary = granted, confirm: Boolean = false, online: Boolean = true) =
        StatusContent(s, p, MainActions(), online = online, now = NOW, confirmDisconnect = confirm)

    val all = listOf(
        ScreenSample("01-pair-scan") { Pairing() },
        ScreenSample("02-pair-typed") { Pairing(SERVER, CODE) },
        ScreenSample("03-pair-restored") { Pairing(notice = SyncError.RESTORED) },
        ScreenSample("04-pair-not-offered") { Pairing(SERVER, CODE, problem = SyncApp.PairResult.NotSupported) },
        ScreenSample("05-status-synced") { Paired() },
        ScreenSample("06-status-first-import") {
            Paired(synced.copy(backfillPending = true, backfillDone = total * 3 / 8, backfillTotal = total))
        },
        ScreenSample("07-status-offline") { Paired(synced.copy(lastError = SyncError.OFFLINE), online = false) },
        ScreenSample("08-status-battery") { Paired(p = granted.copy(batteryUnrestricted = false)) },
        ScreenSample("09-access-partial") { Paired(p = granted.copy(grantedTypes = total * 2 / 3)) },
        ScreenSample("10-access-background-history-off") { Paired(p = granted.copy(background = false, history = false)) },
        ScreenSample("11-error-token-revoked") { Paired(synced.copy(lastError = SyncError.UNAUTHORIZED)) },
        ScreenSample("12-error-app-too-old") { Paired(synced.copy(lastError = SyncError.APP_TOO_OLD)) },
        ScreenSample("13-error-health-connect-missing") { HealthConnectGateContent(Readiness.INSTALL_OR_UPDATE, paired = false, MainActions()) },
        ScreenSample("14-disconnect-confirm") { Paired(confirm = true) },
        ScreenSample("15-privacy") { PrivacyContent() },
        ScreenSample("16-error-health-connect-outdated") { HealthConnectGateContent(Readiness.FEATURES_MISSING, paired = true, MainActions()) },
        ScreenSample("17-error-health-connect-unsupported") { HealthConnectGateContent(Readiness.UNSUPPORTED, paired = false, MainActions()) },
        ScreenSample("18-status-syncing") {
            StatusContent(
                synced.copy(lastSuccessAt = null, backfillPending = true, backfillDone = total / 8, backfillTotal = total),
                granted, MainActions(), running = true, now = NOW,
            )
        },
    )
}

@Composable
private fun Show(i: Int) = HealthLogTheme { Samples.all[i].content() }

@PreviewLightDark @Composable private fun PairScan() = Show(0)
@PreviewLightDark @Composable private fun PairTyped() = Show(1)
@PreviewLightDark @Composable private fun PairRestored() = Show(2)
@PreviewLightDark @Composable private fun PairNotOffered() = Show(3)
@PreviewLightDark @Composable private fun StatusSynced() = Show(4)
@PreviewLightDark @Composable private fun StatusFirstImport() = Show(5)
@PreviewLightDark @Composable private fun StatusOffline() = Show(6)
@PreviewLightDark @Composable private fun StatusBattery() = Show(7)
@PreviewLightDark @Composable private fun AccessPartial() = Show(8)
@PreviewLightDark @Composable private fun AccessBackgroundHistoryOff() = Show(9)
@PreviewLightDark @Composable private fun ErrorTokenRevoked() = Show(10)
@PreviewLightDark @Composable private fun ErrorAppTooOld() = Show(11)
@PreviewLightDark @Composable private fun ErrorHealthConnectMissing() = Show(12)
@PreviewLightDark @Composable private fun DisconnectConfirm() = Show(13)
@PreviewLightDark @Composable private fun Privacy() = Show(14)
@PreviewLightDark @Composable private fun ErrorHealthConnectOutdated() = Show(15)
@PreviewLightDark @Composable private fun ErrorHealthConnectUnsupported() = Show(16)
@PreviewLightDark @Composable private fun StatusSyncing() = Show(17)
