package dev.healthlog.sync.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.PreviewLightDark
import androidx.compose.ui.tooling.preview.PreviewParameter
import androidx.compose.ui.tooling.preview.PreviewParameterProvider
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.RunEntry
import dev.healthlog.sync.sync.SourceSeen
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.Work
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

    private val nothingAllowed = granted.copy(grantedTypes = 0, background = false, history = false, checked = true)
    private val hoursAgo = synced.copy(lastSuccessAt = NOW - 3 * 3_600_000L)
    private val monthsAgo = synced.copy(lastSuccessAt = NOW - 120 * 24 * 3_600_000L)

    /** A first import part way through: some types in, the rest counting. */
    private val importing = listOf(
        TypeProgress("BloodPressureRecord", done = true, sent = 1_284, stored = 1_284),
        TypeProgress("HeartRateRecord", done = false, sent = 48_210, stored = 48_210),
        TypeProgress("SleepSessionRecord", done = false, sent = 412, stored = 409, skipped = mapOf("unmapped_stage" to 3L)),
        TypeProgress("StepsRecord", done = true, sent = 1_906, stored = 1_906),
        TypeProgress("WeightRecord", done = true, sent = 731, stored = 12, skipped = mapOf("same_reading_other_source" to 719L)),
        TypeProgress("OxygenSaturationRecord", done = false, sent = 0, stored = 0),
    )

    @Composable
    private fun Pairing(server: String = "", code: String = "", problem: SyncApp.PairResult? = null, notice: String? = null) =
        PairingContent(server, code, {}, {}, busy = false, problem = problem, notice = notice, onConnect = {}, onPrivacy = {})

    @Composable
    private fun Paired(
        s: Status = synced,
        p: PermissionSummary = granted,
        confirm: Boolean = false,
        work: Work = Work(),
        net: Net = Net(),
        rows: List<TypeProgress> = emptyList(),
        paused: Int? = null,
        routes: Int = 0,
        top: @Composable () -> Unit = {},
    ) = StatusContent(
        s, p, MainActions(),
        work = work, net = net, importRows = rows, openRoutes = routes, pausedHours = paused, now = NOW, confirmDisconnect = confirm, top = top,
    )

    @Composable
    private fun Link(replaces: String? = null, problem: SyncApp.PairResult? = null) =
        LinkCard(SERVER, replaces, busy = false, problem = problem, onConnect = {}, onDrop = {})

    @Composable
    private fun Data(offered: List<RecordKind>?, problem: String? = null) = DataContent(
        "healthlog.example.org", offered, RecordKinds.preset(offered.orEmpty(), off = emptySet(), granted = emptySet()), problem,
        onContinue = {}, onRetry = {}, onPrivacy = {},
    )

    val all = listOf(
        ScreenSample("01-pair-scan") { Pairing() },
        ScreenSample("02-pair-typed") { Pairing(SERVER, CODE) },
        ScreenSample("03-pair-restored") { Pairing(notice = SyncError.RESTORED) },
        ScreenSample("04-pair-not-offered") { Pairing(SERVER, CODE, problem = SyncApp.PairResult.NotSupported) },
        ScreenSample("05-status-synced") { Paired() },
        ScreenSample("06-status-first-import") {
            Paired(synced.copy(backfillPending = true, backfillDone = 3, backfillTotal = importing.size), rows = importing)
        },
        ScreenSample("07-status-offline") { Paired(synced.copy(lastError = SyncError.OFFLINE), net = Net(online = false)) },
        ScreenSample("08-status-battery") { Paired(p = granted.copy(batteryUnrestricted = false)) },
        ScreenSample("09-access-partial") { Paired(p = granted.copy(grantedTypes = total * 2 / 3)) },
        ScreenSample("10-access-background-history-off") { Paired(p = granted.copy(background = false, history = false)) },
        ScreenSample("11-error-token-revoked") { Paired(synced.copy(lastError = SyncError.UNAUTHORIZED)) },
        ScreenSample("12-error-app-too-old") { Paired(synced.copy(lastError = SyncError.APP_TOO_OLD)) },
        ScreenSample("13-error-health-connect-missing") { HealthConnectGateContent(Readiness.INSTALL_OR_UPDATE, paired = false, MainActions()) },
        ScreenSample("14-disconnect-confirm") { Paired(confirm = true) },
        ScreenSample("15-privacy") { PrivacyContent(onFull = {}) },
        ScreenSample("16-error-health-connect-outdated") { HealthConnectGateContent(Readiness.FEATURES_MISSING, paired = true, MainActions()) },
        ScreenSample("17-error-health-connect-unsupported") { HealthConnectGateContent(Readiness.UNSUPPORTED, paired = false, MainActions()) },
        ScreenSample("18-status-syncing") {
            StatusContent(
                synced.copy(lastSuccessAt = null, backfillPending = true, backfillDone = 3, backfillTotal = importing.size),
                granted, MainActions(), work = Work(running = true), importRows = importing, now = NOW,
            )
        },
        ScreenSample("19-status-paused-samsung") {
            Paired(synced.copy(lastSuccessAt = NOW - 31 * 3_600_000L), p = granted.copy(vendorFix = Fix.NEVER_SLEEPING, hibernates = true), paused = 31)
        },
        ScreenSample("20-status-rarely-started") {
            Paired(synced.copy(standbyBucket = Background.BUCKET_RARE), p = granted.copy(batteryUnrestricted = false))
        },
        ScreenSample("21-screen-time-off") { Paired(synced.copy(screenTimeWanted = true)) },
        ScreenSample("22-screen-time-on") {
            Paired(synced.copy(screenTimeWanted = true, screenTimeApps = true), p = granted.copy(usageAccess = true))
        },
        ScreenSample("23-routes-to-allow") { Paired(synced.copy(routesWanted = true), routes = 12) },
        ScreenSample("24-pair-link") { PairingPage(notice = null, onPrivacy = {}) { Link() } },
        ScreenSample("25-pair-link-certificate") {
            PairingPage(notice = null, onPrivacy = {}) { Link(problem = SyncApp.PairResult.NoConnection(SyncError.CERTIFICATE)) }
        },
        ScreenSample("26-pair-link-while-connected") { Paired(top = { Link(replaces = "https://old.example.org") }) },
        ScreenSample("27-status-choose-data") {
            Paired(synced.copy(lastSuccessAt = null, backfillPending = true, agreed = false), p = nothingAllowed)
        },
        ScreenSample("28-error-permissions-gone") { Paired(monthsAgo, p = nothingAllowed.copy(hibernates = true), paused = 120 * 24) },
        ScreenSample("29-error-server-unreachable") { Paired(hoursAgo.copy(lastError = SyncError.SERVER_UNREACHABLE)) },
        ScreenSample("30-error-certificate") { Paired(hoursAgo.copy(lastError = SyncError.CERTIFICATE)) },
        ScreenSample("31-status-waits-for-wifi") {
            Paired(hoursAgo.copy(wifiOnly = true), work = Work(queued = true, startsNow = true), net = Net(metered = true))
        },
        ScreenSample("32-status-next-try") {
            Paired(hoursAgo.copy(lastError = SyncError.OFFLINE), work = Work(queued = true, retryAt = NOW + 12 * 60_000))
        },
        ScreenSample("33-background-samsung") { Paired(p = granted.copy(vendorFix = Fix.NEVER_SLEEPING)) },
        ScreenSample("34-background-unused") { Paired(p = granted.copy(hibernates = true)) },
        ScreenSample("35-status-starting") { Paired(hoursAgo, work = Work(queued = true, startsNow = true)) },
        ScreenSample("36-pair-link-same-server") { Paired(top = { Link(replaces = SERVER) }) },
        ScreenSample("37-choose-data") { Data(RecordKinds.all) },
        ScreenSample("38-choose-data-no-answer") { Data(offered = null, problem = SyncError.SERVER_UNREACHABLE) },
        ScreenSample("39-history") {
            HistoryContent(
                synced.copy(
                    sources = mapOf("com.example.watch" to SourceSeen(NOW - 9 * 60_000), "com.example.scale" to SourceSeen(NOW - 26 * 3_600_000L)),
                    runs = listOf(
                        RunEntry(NOW - 4 * 60_000, firstImport = false, sent = 120, stored = 117, skipped = mapOf("same_reading_other_source" to 3L)),
                        RunEntry(NOW - 25 * 3_600_000L, firstImport = true, sent = 51_812, stored = 51_812),
                    ),
                ),
                importing, now = NOW,
            )
        },
        ScreenSample("40-status-paused") {
            Paired(synced.copy(importPaused = true, backfillPending = true, backfillDone = 3, backfillTotal = importing.size), rows = importing)
        },
    )
}

private class EverySample : PreviewParameterProvider<ScreenSample> {
    override val values = Samples.all.asSequence()
}

@PreviewLightDark
@Composable
private fun Screens(@PreviewParameter(EverySample::class) sample: ScreenSample) = HealthLogTheme { sample.content() }
