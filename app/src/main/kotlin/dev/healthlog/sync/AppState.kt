package dev.healthlog.sync

import android.content.Context
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.core.stringSetPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.auth.TokenVault
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.screen.UsageAccess
import dev.healthlog.sync.sync.RunEntry
import dev.healthlog.sync.sync.RunLog
import dev.healthlog.sync.sync.SourceSeen
import dev.healthlog.sync.sync.Tally
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.time.ZoneId
import java.util.UUID

/** What the status screen shows. Error texts are codes, the UI words them. */
data class Status(
    val paired: Boolean,
    val server: String?,
    val lastSuccessAt: Long?,
    val lastError: String?,
    val lastSent: Int,
    val backfillPending: Boolean,
    /** Records the server refused and the app skipped in the last run. */
    val lastDropped: Int = 0,
    /** Data types whose first import is complete, of [backfillTotal]. */
    val backfillDone: Int = 0,
    val backfillTotal: Int = 0,
    /** Syncs only on an unmetered network. */
    val wifiOnly: Boolean = false,
    /** The standby bucket the last hourly run saw; see [dev.healthlog.sync.ui.Background]. */
    val standbyBucket: Int? = null,
    /** The server takes screen time; the card shows only then. Written by every run. */
    val screenTimeWanted: Boolean = false,
    /** App names go with the screen time. Off until the user switches it on. */
    val screenTimeApps: Boolean = false,
    /** The server takes GPS tracks of workouts. Written by every run. */
    val routesWanted: Boolean = false,
    /** When a run last sent something; [lastSuccessAt] is when one last checked. */
    val lastDataAt: Long? = null,
    /** Runs that sent something, newest first; see [RunLog]. */
    val runs: List<RunEntry> = emptyList(),
    /** The newest record sent per app that writes to Health Connect. */
    val sources: Map<String, SourceSeen> = emptyMap(),
    /** Background hints the user has dealt with or put off; names of [dev.healthlog.sync.ui.Hold]. */
    val putOff: Set<String> = emptySet(),
    /** A run of this pairing has read Health Connect. With nothing allowed any more, that access was lost. */
    val healthRead: Boolean = false,
    /** When Android last let an hourly run start on its own, whatever came of it. */
    val lastRunAt: Long? = null,
    /**
     * The user has read what goes where and went on to Health Connect, for
     * this connection. No health data is read before, whatever the phone
     * already allows. See [dev.healthlog.sync.ui.DataContent].
     */
    val agreed: Boolean = true,
    /** The types that are of use to the server, see [RecordKinds.useful]; null until it was asked. */
    val usefulTypes: Set<String>? = null,
    /** The groups the user switched off. They are neither asked for nor read. */
    val groupsOff: Set<DataGroup> = emptySet(),
    /** The user paused the first import, see [AppState.importPaused]. */
    val importPaused: Boolean = false,
)

/** See [AppState.importScope]. */
data class ImportScope(val pairingId: String?, val types: Set<String>)

/** What a worker needs to talk to the server, bound to one pairing. */
data class Pairing(val server: String, val token: String, val id: String)

object SyncError {
    const val UNAUTHORIZED = "unauthorized"
    const val OFFLINE = "offline"
    const val SERVER = "server"

    /** The phone has a network, the server does not answer. */
    const val SERVER_UNREACHABLE = "server_unreachable"

    /** The server answers, but not to this app: switched off, or something in front of it blocks the way. */
    const val SERVER_REFUSED = "server_refused"

    /** The server's certificate is not one this phone accepts. Settled on the server, not here. */
    const val CERTIFICATE = "certificate"
    const val NO_PERMISSION = "no_permission"
    const val NO_BACKGROUND = "no_background"
    /** Health Connect is missing or too old; the Play Store fixes it. */
    const val HEALTH_CONNECT_UNAVAILABLE = "health_connect_unavailable"

    /** Health Connect is there but cannot read in the background or the full history. */
    const val HEALTH_CONNECT_OUTDATED = "health_connect_outdated"

    /** Health Connect cannot run on this phone at all. */
    const val HEALTH_CONNECT_UNSUPPORTED = "health_connect_unsupported"
    const val APP_TOO_OLD = "app_too_old"
    const val RATE_LIMITED = "rate_limited"

    /** Health Connect did not answer: it is starting, migrating or busy. */
    const val HEALTH_CONNECT_BUSY = "health_connect_busy"

    /** Both in one run: a type could not be read, and the server failed on the days of phone use. */
    const val SERVER_AND_HEALTH_CONNECT_BUSY = "server_and_health_connect_busy"

    /** The phone was restored from a backup: the pairing came along, its key did not. */
    const val RESTORED = "restored"

    /**
     * The server takes types the user has not allowed; everything else syncs.
     * Not an error: it is said once per type and never shown as the run's outcome.
     */
    const val SOME_NOT_ALLOWED = "some_not_allowed"

    /** Errors only the user can fix on this phone. These get one notification right away; for the rest see [shouldNotify]. */
    val needsUser = setOf(
        UNAUTHORIZED, NO_PERMISSION, NO_BACKGROUND,
        HEALTH_CONNECT_UNAVAILABLE, HEALTH_CONNECT_OUTDATED, HEALTH_CONNECT_UNSUPPORTED,
        APP_TOO_OLD, RESTORED,
    )

    /**
     * The server gave the app no answer. How long that lasts decides about a
     * notification, and for that the two are one problem: a server that is off
     * at night and has a bad certificate by day is said once.
     */
    val noAnswer = setOf(SERVER_UNREACHABLE, CERTIFICATE)

    /** A certificate does not mend itself, but a hotel's Wi-Fi can fake a bad one for a while. */
    private const val CERTIFICATE_AFTER_MS = 3_600_000L

    /** Most outages are over within a day. */
    private const val UNREACHABLE_AFTER_MS = 24 * 3_600_000L

    /** The server answered the call, with an error. */
    private val answers = setOf(UNAUTHORIZED, APP_TOO_OLD, SERVER, SERVER_REFUSED, SERVER_AND_HEALTH_CONNECT_BUSY)

    /**
     * Whether [code] deserves a notification, given the codes that were
     * [notified] since a run last got past its problems. One per problem, also
     * when two of them take turns. A server that gives no answer is said once
     * it has been silent for long enough, [silentSince] the first run that met
     * it; see [silence].
     */
    fun shouldNotify(code: String, notified: Set<String>, silentSince: Long? = null, now: Long = 0): Boolean {
        val silent = if (silentSince == null) 0L else now - silentSince
        val told = if (code in noAnswer) notified.any { it in noAnswer } else code in notified
        return !told && when (code) {
            CERTIFICATE -> silent >= CERTIFICATE_AFTER_MS
            SERVER_UNREACHABLE -> silent >= UNREACHABLE_AFTER_MS
            else -> code in needsUser
        }
    }

    /**
     * Since when the server has been silent, after a run that ended with
     * [code]. Counted from the first run without an answer and not from the
     * last sync, because a phone that was off for a week knows nothing about
     * the server. Any answer ends the silence, see also [AppState.recordAnswer].
     * A run that had no network, or stopped at Health Connect or at a missing
     * permission, learns nothing new about the server.
     */
    fun silence(code: String, since: Long?, now: Long): Long? = when (code) {
        in noAnswer -> since ?: now
        in answers -> null
        else -> since
    }

    /** The code for a call that got no whole answer. Decided when it fails: later the network may be another one. */
    fun forConnection(certificate: Boolean, online: Boolean): String = when {
        certificate -> CERTIFICATE
        online -> SERVER_UNREACHABLE
        else -> OFFLINE
    }

    /**
     * A stored token that will never open again, see [TokenVault.opens]. When
     * the keystore cannot answer ([opens] null) nothing is decided, as on iOS,
     * where a keychain that is not readable yet must not reset a pairing.
     */
    fun isOrphaned(sealedToken: String?, opens: Boolean?): Boolean =
        sealedToken != null && opens == false

    /** Problems the app keeps trying to get past; a later run may, without anything changing on this phone. */
    val transient = setOf(
        OFFLINE, SERVER, RATE_LIMITED, HEALTH_CONNECT_BUSY, SERVER_AND_HEALTH_CONNECT_BUSY,
        SERVER_UNREACHABLE, SERVER_REFUSED, CERTIFICATE,
    )

    /**
     * The code for a read Health Connect refused in the middle of a run. With
     * background reading off that is the reason (the app left the foreground);
     * otherwise a data type was revoked.
     */
    fun forRefusedRead(backgroundGranted: Boolean): String = if (backgroundGranted) NO_PERMISSION else NO_BACKGROUND

    /**
     * Whether the permissions as they are now settle the stored error [code],
     * so the status need not wait for the next run to stop showing it. Asked
     * only once Health Connect is there and current, which settles the errors
     * about that.
     */
    fun settledByPermissions(code: String?, anyTypeGranted: Boolean, backgroundGranted: Boolean): Boolean = when (code) {
        NO_PERMISSION -> anyTypeGranted
        NO_BACKGROUND -> backgroundGranted
        HEALTH_CONNECT_UNAVAILABLE, HEALTH_CONNECT_OUTDATED, HEALTH_CONNECT_UNSUPPORTED -> true
        else -> false
    }

    /** Types in [missing] the user was not told about yet. */
    fun untold(missing: Set<String>, told: Set<String>): Set<String> = missing - told
}

private val LAST_ERROR = stringPreferencesKey("last_error")

/**
 * For the file with the pairing when it does not parse any more: the pairing
 * is gone, and the user is asked to connect again as after [AppState.dropOrphanedPairing].
 */
internal val connectAgain = ReplaceFileCorruptionHandler<Preferences> { preferencesOf(LAST_ERROR to SyncError.RESTORED) }

private val Context.appDataStore by preferencesDataStore(name = "app", corruptionHandler = connectAgain)

/** Pairing, install id and the last run's outcome. */
class AppState(private val context: Context) {
    private object Keys {
        val server = stringPreferencesKey("server")
        val sealedToken = stringPreferencesKey("token")
        val installId = stringPreferencesKey("install_id")
        val lastSuccessAt = longPreferencesKey("last_success_at")
        val lastError = LAST_ERROR
        val lastSent = intPreferencesKey("last_sent")
        val backfillPending = intPreferencesKey("backfill_pending")
        val lastDropped = intPreferencesKey("last_dropped")
        val backfillDone = intPreferencesKey("backfill_done")
        val backfillTotal = intPreferencesKey("backfill_total")
        val pairingId = stringPreferencesKey("pairing_id")
        val notified = stringSetPreferencesKey("notified")
        val silentSince = longPreferencesKey("silent_since")
        val askedNotifications = intPreferencesKey("asked_notifications")
        val toldMissing = stringSetPreferencesKey("told_missing")
        val importTypes = stringSetPreferencesKey("import_types")
        val wifiOnly = intPreferencesKey("wifi_only")
        val standbyBucket = intPreferencesKey("standby_bucket")
        val screenTimeWanted = intPreferencesKey("screen_time_wanted")
        val screenTimeApps = intPreferencesKey("screen_time_apps")
        val routesWanted = intPreferencesKey("routes_wanted")
        val lastDataAt = longPreferencesKey("last_data_at")
        val runs = stringPreferencesKey("runs")
        val sources = stringPreferencesKey("sources")
        val putOff = stringSetPreferencesKey("put_off")
        val lastRunAt = longPreferencesKey("last_run_at")
        val agreed = intPreferencesKey("agreed")
        val usefulTypes = stringSetPreferencesKey("useful_types")
        val groupsOff = stringSetPreferencesKey("groups_off")
        val importHeldUntil = longPreferencesKey("import_held_until")
    }

    private val json = Json { ignoreUnknownKeys = true }
    private val runsSerializer = ListSerializer(RunEntry.serializer())
    private val sourcesSerializer = MapSerializer(String.serializer(), SourceSeen.serializer())

    /** A stored list that does not parse (written by a later version, say) starts over rather than failing the screen. */
    private fun runs(p: Preferences): List<RunEntry> =
        p[Keys.runs]?.let { runCatching { json.decodeFromString(runsSerializer, it) }.getOrNull() }.orEmpty()

    private fun sources(p: Preferences): Map<String, SourceSeen> =
        p[Keys.sources]?.let { runCatching { json.decodeFromString(sourcesSerializer, it) }.getOrNull() }.orEmpty()

    val status: Flow<Status> = context.appDataStore.data.map(::toStatus)

    private fun toStatus(p: Preferences) = Status(
        paired = p[Keys.sealedToken] != null,
        server = p[Keys.server],
        lastSuccessAt = p[Keys.lastSuccessAt],
        lastError = p[Keys.lastError],
        lastSent = p[Keys.lastSent] ?: 0,
        // Screen time alone brings no history along, so nothing is said to be on its way.
        backfillPending = (p[Keys.backfillPending] ?: 1) == 1 && (healthRead(p) || p[Keys.lastSuccessAt] == null),
        lastDropped = p[Keys.lastDropped] ?: 0,
        backfillDone = p[Keys.backfillDone] ?: 0,
        backfillTotal = p[Keys.backfillTotal] ?: 0,
        wifiOnly = p[Keys.wifiOnly] == 1,
        standbyBucket = p[Keys.standbyBucket],
        screenTimeWanted = p[Keys.screenTimeWanted] == 1,
        screenTimeApps = p[Keys.screenTimeApps] == 1,
        routesWanted = p[Keys.routesWanted] == 1,
        lastDataAt = p[Keys.lastDataAt],
        runs = runs(p),
        sources = sources(p),
        putOff = p[Keys.putOff].orEmpty(),
        healthRead = healthRead(p),
        lastRunAt = p[Keys.lastRunAt],
        agreed = agreed(p[Keys.agreed], healthRead(p), p[Keys.lastSuccessAt]),
        usefulTypes = p[Keys.usefulTypes],
        groupsOff = groupsOff(p),
        importPaused = p[Keys.importHeldUntil] == PAUSED,
    )

    private fun healthRead(p: Preferences): Boolean = !p[Keys.importTypes].isNullOrEmpty()

    private fun groupsOff(p: Preferences): Set<DataGroup> {
        val names = p[Keys.groupsOff].orEmpty()
        return DataGroup.entries.filter { it.name in names }.toSet()
    }

    /**
     * The pairing that scopes the per-type progress, and the types that were
     * read last, which are the rows of the first-import list. A type the user
     * revoked since drops out of it with the next run that reads any.
     */
    val importScope: Flow<ImportScope> = context.appDataStore.data.map {
        ImportScope(it[Keys.pairingId], it[Keys.importTypes].orEmpty())
    }

    suspend fun installId(): String {
        context.appDataStore.data.first()[Keys.installId]?.let { return it }
        val id = UUID.randomUUID().toString()
        context.appDataStore.edit { it[Keys.installId] = id }
        return id
    }

    /** A fresh install id, for a server that has the old one paired with another account. */
    suspend fun renewInstallId(): String {
        val id = UUID.randomUUID().toString()
        context.appDataStore.edit { it[Keys.installId] = id }
        return id
    }

    suspend fun pairing(): Pairing? {
        val p = context.appDataStore.data.first()
        val server = p[Keys.server] ?: return null
        val id = p[Keys.pairingId] ?: return null
        val token = p[Keys.sealedToken]?.let(TokenVault::decrypt) ?: return null
        return Pairing(server, token, id)
    }

    suspend fun pairingId(): String? = context.appDataStore.data.first()[Keys.pairingId]

    /**
     * A restored phone brings the stored pairing along but not the keystore key
     * that opens its token (and backups are switched off, but device-transfer
     * tools vary). The app would look connected and never sync. Such a pairing
     * is dropped, so the app asks to connect again instead of going quiet.
     *
     * @return true when a pairing was dropped.
     */
    suspend fun dropOrphanedPairing(): Boolean {
        val p = context.appDataStore.data.first()
        if (!SyncError.isOrphaned(p[Keys.sealedToken], p[Keys.sealedToken]?.let(TokenVault::opens))) {
            // A pairing from before pairing ids existed gets one now.
            if (p[Keys.sealedToken] != null && p[Keys.pairingId] == null) {
                context.appDataStore.edit { it[Keys.pairingId] = UUID.randomUUID().toString() }
            }
            return false
        }
        clear()
        // For the screen; a run that meets it also notifies.
        context.appDataStore.edit { it[Keys.lastError] = SyncError.RESTORED }
        return true
    }

    /**
     * [sealedToken] comes from [TokenVault.encrypt].
     *
     * @return the id of the new pairing, which scopes its sync progress.
     */
    suspend fun savePairing(server: String, sealedToken: String): String {
        val id = UUID.randomUUID().toString()
        context.appDataStore.edit {
            // What the last pairing reached says nothing about this one. What
            // the user set for this phone stays; sending health data and app
            // names was a yes to the old connection and is asked again.
            it.keepOnly(
                Keys.installId, Keys.askedNotifications, Keys.wifiOnly,
                Keys.standbyBucket, Keys.lastRunAt, Keys.putOff,
            )
            it[Keys.server] = server
            it[Keys.sealedToken] = sealedToken
            it[Keys.pairingId] = id
            it[Keys.agreed] = 0
            it[Keys.groupsOff] = DataGroup.entries.filter { g -> g.sensitive }.map { g -> g.name }.toSet()
        }
        return id
    }

    /**
     * Whether a run that began for [pairingId] without the groups in [off] may
     * still send what it reads: the phone was not paired again, and the user
     * has switched no other group off since.
     */
    suspend fun stillAllows(pairingId: String, off: Set<DataGroup>): Boolean {
        val p = context.appDataStore.data.first()
        return p[Keys.pairingId] == pairingId && off.containsAll(groupsOff(p))
    }

    /** What a run brought over. One that read no health data ([backfillTotal] 0) says nothing about the first import. */
    suspend fun recordSuccess(
        at: Long,
        sent: Int,
        backfillPending: Boolean,
        dropped: Int = 0,
        backfillDone: Int = 0,
        backfillTotal: Int = 0,
        answered: Tally = Tally(),
        sources: Map<String, Long> = emptyMap(),
        firstImport: Boolean = false,
    ) {
        context.appDataStore.edit {
            if (sent > 0) {
                it[Keys.lastDataAt] = at
                val entry = RunEntry(at, firstImport, sent, answered.stored, answered.skipped, answered.partial)
                it[Keys.runs] = json.encodeToString(runsSerializer, RunLog.append(runs(it), entry))
            }
            if (sources.isNotEmpty()) {
                val merged = RunLog.mergeSources(sources(it), sources, at, ZoneId.systemDefault())
                it[Keys.sources] = json.encodeToString(sourcesSerializer, merged)
            }
            if (backfillTotal > 0) {
                it[Keys.backfillDone] = backfillDone
                it[Keys.backfillTotal] = backfillTotal
                // A type Health Connect could not read has its history still to come.
                it[Keys.backfillPending] = if (backfillPending || backfillDone < backfillTotal) 1 else 0
            }
            it[Keys.lastSuccessAt] = at
            it[Keys.lastSent] = sent
            it[Keys.lastDropped] = dropped
            it.settle()
        }
    }

    /**
     * True when [missing] holds a type the user was not told about yet, and
     * remembers all of them, so each missing type is said once and only once.
     * What is missing at the first sync of a connection the user has just left
     * out by hand, and is not told. Nothing is claimed while a notification
     * would not be [heard].
     */
    suspend fun claimMissingNotice(missing: Set<String>, heard: Boolean = true): Boolean {
        var claim = false
        context.appDataStore.edit {
            val told = it[Keys.toldMissing]
            claim = told != null && heard && SyncError.untold(missing, told).isNotEmpty()
            if (told == null || claim) it[Keys.toldMissing] = told.orEmpty() + missing
        }
        return claim
    }

    /**
     * True the first time only: the app asks for the notification permission
     * once, and once more when it was there and is gone, because Android takes
     * it back with the others; see [notificationsAllowed].
     */
    suspend fun firstNotificationAsk(): Boolean {
        var first = false
        context.appDataStore.edit {
            first = it[Keys.askedNotifications] == null
            it[Keys.askedNotifications] = 1
        }
        return first
    }

    /** The notification permission is there. */
    suspend fun notificationsAllowed() {
        context.appDataStore.edit { it.remove(Keys.askedNotifications) }
    }

    /**
     * Stores what a run of the pairing [pairingId] ended with. A run that ends
     * after the phone was paired again says nothing about the new pairing.
     *
     * @return whether to notify; see [SyncError.shouldNotify]. While a
     * notification would not be [heard] the one a problem gets is not used up.
     */
    suspend fun recordError(code: String, pairingId: String?, now: Long = System.currentTimeMillis(), heard: Boolean = true): Boolean {
        var notify = false
        context.appDataStore.edit {
            if (it[Keys.pairingId] != pairingId) return@edit
            val since = SyncError.silence(code, it[Keys.silentSince], now)
            if (since == null) it.remove(Keys.silentSince) else it[Keys.silentSince] = since
            val notified = it[Keys.notified].orEmpty()
            notify = heard && SyncError.shouldNotify(code, notified, since, now)
            if (notify) it[Keys.notified] = notified + code
            it[Keys.lastError] = code
        }
        return notify
    }

    /** The server answered: what earlier runs met on the way to it is over, whatever else this run finds. */
    suspend fun recordAnswer() {
        context.appDataStore.edit {
            it.remove(Keys.silentSince)
            it[Keys.notified] = it[Keys.notified].orEmpty() - SyncError.noAnswer
            if (it[Keys.lastError] in SyncError.transient) it.remove(Keys.lastError)
        }
    }

    suspend fun lastError(): String? = context.appDataStore.data.first()[Keys.lastError]

    /**
     * Forgets the stored error and that it was notified. Called as soon as a
     * run is past its checks, not only when it ends: a first import takes long,
     * and the status would show a problem that is already solved all that time.
     */
    suspend fun clearError() {
        context.appDataStore.edit { it.settle() }
    }

    private fun MutablePreferences.settle() {
        remove(Keys.lastError)
        remove(Keys.notified)
        remove(Keys.silentSince)
    }

    /** How far the first import is, written while it runs. */
    suspend fun recordBackfillProgress(done: Int, total: Int) {
        context.appDataStore.edit {
            it[Keys.backfillDone] = done
            it[Keys.backfillTotal] = total
        }
    }

    /** The first import stays out of the foreground until [until], or until the user opens the app or syncs; see [releaseImport]. */
    suspend fun holdImport(until: Long = PAUSED) {
        context.appDataStore.edit { it[Keys.importHeldUntil] = until }
    }

    suspend fun releaseImport() {
        context.appDataStore.edit { it.remove(Keys.importHeldUntil) }
    }

    suspend fun importHeld(now: Long = System.currentTimeMillis()): Boolean =
        now < (context.appDataStore.data.first()[Keys.importHeldUntil] ?: 0)

    /** The user paused the first import. After Android's six hours it is only held for a while. */
    suspend fun importPaused(): Boolean = context.appDataStore.data.first()[Keys.importHeldUntil] == PAUSED

    suspend fun wifiOnly(): Boolean = context.appDataStore.data.first()[Keys.wifiOnly] == 1

    suspend fun setWifiOnly(on: Boolean) {
        context.appDataStore.edit { it[Keys.wifiOnly] = if (on) 1 else 0 }
    }

    /**
     * Written by hourly runs while the app is not in front. Opening it moves
     * it to the active bucket and lets a run start that is long overdue, so
     * with the app in front neither says anything about the background.
     */
    suspend fun recordBackgroundRun(bucket: Int, at: Long = System.currentTimeMillis()) {
        context.appDataStore.edit {
            it[Keys.standbyBucket] = bucket
            it[Keys.lastRunAt] = at
        }
    }

    suspend fun screenTimeApps(): Boolean = context.appDataStore.data.first()[Keys.screenTimeApps] == 1

    suspend fun setScreenTimeApps(on: Boolean) {
        context.appDataStore.edit { it[Keys.screenTimeApps] = if (on) 1 else 0 }
    }

    /** The user has dealt with a background hint, or wants it later; see [Status.putOff]. */
    suspend fun putOff(hint: String) {
        context.appDataStore.edit { it[Keys.putOff] = it[Keys.putOff].orEmpty() + hint }
    }

    /**
     * What the server of the pairing [pairingId] takes, for the screens. An
     * answer that lists no type at all leaves the types as they were, and one
     * that comes after the phone was paired again says nothing.
     */
    suspend fun recordOffer(pairingId: String?, server: StateResponse) {
        val useful = RecordKinds.useful(server)
        context.appDataStore.edit {
            if (it[Keys.pairingId] != pairingId) return@edit
            if (useful.isNotEmpty()) it[Keys.usefulTypes] = useful
            it[Keys.screenTimeWanted] = if (UsageAccess.OFFERED && WireAggregate.SCREEN_TIME in server.wantedAggregates) 1 else 0
            it[Keys.routesWanted] = if (server.takesRoutes) 1 else 0
        }
    }

    /**
     * The user went on to Health Connect with [on] switched on of the groups
     * in [offered]. A group that was not offered keeps what was set for it,
     * so a sensitive one stays off until the user has seen and switched it.
     */
    suspend fun agree(offered: Set<DataGroup>, on: Set<DataGroup>) {
        context.appDataStore.edit {
            it[Keys.agreed] = 1
            it[Keys.groupsOff] = (groupsOff(it) - offered + (offered - on)).map { g -> g.name }.toSet()
        }
    }

    /**
     * The types a run of the pairing [pairingId] reads, written when it starts
     * to read them; see [importScope] and [Status.healthRead]. A type that
     * joins after the first import was done brings a history of its own, so the
     * import is on again from here and not only once this run has ended.
     */
    suspend fun recordImportTypes(pairingId: String?, types: Set<String>) {
        context.appDataStore.edit {
            if (it[Keys.pairingId] != pairingId) return@edit
            val before = it[Keys.importTypes].orEmpty()
            it[Keys.importTypes] = types
            if (it[Keys.backfillPending] == 0 && before.isNotEmpty() && !before.containsAll(types)) {
                it[Keys.backfillPending] = 1
                it[Keys.backfillDone] = types.count(before::contains)
                it[Keys.backfillTotal] = types.size
            }
        }
    }

    /** Forget token, server and sync progress. Data on the server stays. */
    suspend fun clear() {
        context.appDataStore.edit { it.keepOnly(Keys.installId, Keys.askedNotifications) }
        TokenVault.deleteKey()
    }

    private fun MutablePreferences.keepOnly(vararg keys: Preferences.Key<*>) {
        for (key in asMap().keys - keys.toSet()) remove(key)
    }

    companion object {
        /** Until the user goes on with it, see [importPaused]. */
        private const val PAUSED = Long.MAX_VALUE

        /**
         * See [Status.agreed]. A new pairing stores 0 and [agree] stores 1.
         * Nothing [stored] means the phone was paired before the app asked:
         * such a connection goes on when it was in use, and versions before
         * 0.3 kept no more of that than the time of the last sync.
         */
        fun agreed(stored: Int?, healthRead: Boolean, lastSuccessAt: Long?): Boolean =
            if (stored == null) healthRead || lastSuccessAt != null else stored == 1
    }
}
