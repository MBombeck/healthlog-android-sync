package dev.healthlog.sync

import android.app.Application
import android.os.Build
import androidx.health.connect.client.HealthConnectClient
import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.VersionInfo
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.api.WireRoutePoint
import dev.healthlog.sync.auth.TokenVault
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.Connectivity
import dev.healthlog.sync.sync.DataStoreSyncStore
import dev.healthlog.sync.sync.ImportProgress
import dev.healthlog.sync.sync.Notifier
import dev.healthlog.sync.sync.ScopedSyncStore
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.SyncEngine
import dev.healthlog.sync.sync.SentDatabase
import dev.healthlog.sync.sync.SyncStore
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.concurrent.ConcurrentHashMap

/** The few shared objects, created once. No DI framework needed at this size. */
class SyncApp : Application() {
    val appState by lazy { AppState(this) }
    private val dataStoreSyncStore by lazy { DataStoreSyncStore(this) }
    val syncStore: SyncStore get() = dataStoreSyncStore

    /** What this phone sent, cleared with [syncStore]. */
    val sent by lazy { SentDatabase(this) }

    /** The first-import list for the status screen; empty when there is nothing to show. */
    val importProgress: Flow<List<TypeProgress>> by lazy {
        combine(appState.importScope, dataStoreSyncStore.states()) { scope, states ->
            val id = scope.pairingId ?: return@combine emptyList()
            ImportProgress.rows(scope.types, ScopedSyncStore.of(states, id))
        }.distinctUntilChanged()
    }

    /** Every type's first-import counts, kept after the import is done, for the history screen. */
    val importTotals: Flow<List<TypeProgress>> by lazy {
        combine(appState.importScope, dataStoreSyncStore.states()) { scope, states ->
            val id = scope.pairingId ?: return@combine emptyList()
            ImportProgress.all(scope.types, ScopedSyncStore.of(states, id))
        }.distinctUntilChanged()
    }

    /** The workouts whose GPS track is still to come, newest first; see [SyncEngine.sendOpenRoutes]. */
    val openRoutes: Flow<List<String>> by lazy {
        combine(appState.importScope, dataStoreSyncStore.followed()) { scope, states ->
            val id = scope.pairingId ?: return@combine emptyList()
            ScopedSyncStore.of(states, id)[SyncEngine.WORKOUT_FOLLOW_STATE]?.openRoutes.orEmpty()
                .entries.sortedByDescending { it.value }.map { it.key }
        }.distinctUntilChanged()
    }

    /**
     * GPS tracks the user gave for a single workout, by its id, until the
     * server has them ([SyncEngine] takes them out). Health Connect hands such a track over once and holds it back
     * again on the next read. In memory only: a track lost with the process is
     * still on the list and can be given again.
     */
    val sharedRoutes: MutableMap<String, List<WireRoutePoint>> = ConcurrentHashMap()
    val api by lazy { HealthLogApi() }

    /** What a run reads from. A test puts its own in here. */
    internal var healthConnect: () -> HealthConnectClient = { HealthConnectClient.getOrCreate(this) }

    sealed interface PairResult {
        data object Ok : PairResult
        data object InvalidServer : PairResult

        /** The server answers but doesn't offer the sync (older than 1.50, or switched off). */
        data object NotSupported : PairResult

        /** The code is unknown, expired or used. */
        data object CodeInvalid : PairResult

        /** No whole answer; [code] is one of [SyncError.forConnection]. */
        data class NoConnection(val code: String) : PairResult

        /** The server is there but answered with an error of its own. */
        data class ServerError(val status: Int) : PairResult

        /** Something on the phone, the keystore for instance. */
        data object Failed : PairResult
    }

    /** A pairing the user asked for: at work while [result] is null, afterwards kept until the screen has dealt with the answer. */
    data class PairAttempt(val server: String, val code: String, val result: PairResult? = null) {
        val atWork: Boolean get() = result == null

        /** What went wrong with this address and code, if they are the ones that were tried. */
        fun problem(server: String, code: String): PairResult? =
            result.takeIf { it != PairResult.Ok && server == this.server && code == this.code }
    }

    internal val scope = MainScope()
    private val attempts = MutableStateFlow<PairAttempt?>(null)
    val attempt: StateFlow<PairAttempt?> = attempts.asStateFlow()
    private var pairing: Job? = null

    /** Storing a pairing and forgetting one take several steps each, and never mix. */
    private val storing = Mutex()

    /**
     * Pairs with a server, one at a time. This belongs to the app and not to
     * the screen: a code works once, and pairing again with the same server
     * ends the old token at once, so an answer that finds the screen rotated
     * away must still be stored.
     */
    fun pair(server: String, code: String) {
        if (attempts.value?.atWork == true) return
        attempts.value = PairAttempt(server, code)
        pairing = scope.launch { attempts.value = PairAttempt(server, code, exchange(server, code)) }
    }

    /** The screen has dealt with the last answer. An attempt at work stays. */
    fun forgetAttempt() {
        if (attempts.value?.atWork == false) attempts.value = null
    }

    /** Exchanges the one-time code for a token and starts syncing. */
    internal suspend fun exchange(serverInput: String, code: String): PairResult {
        val server = HealthLogApi.parseServer(serverInput, allowHttp = BuildConfig.DEBUG)
            ?: return PairResult.InvalidServer
        return try {
            if (VersionInfo.SYNC_FEATURE !in api.version(server).features) return PairResult.NotSupported
            fun request(installId: String) = PairRequest(
                // HealthLog shows it in groups, and a server before 1.51 takes only the bare code.
                code = code.filterNot(Char::isWhitespace).lowercase(),
                installId = installId,
                deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".take(128),
                appVersion = BuildConfig.VERSION_NAME.take(32),
            )
            val response = try {
                api.pair(server, request(appState.installId()))
            } catch (e: ApiException.Failed) {
                // This install id is paired with another account on that server:
                // a new one, and the same code again.
                if (e.code != 409) throw e
                api.pair(server, request(appState.renewInstallId()))
            }
            storing.withLock {
                // First, because the keystore can fail: until here the old connection is untouched.
                val sealed = TokenVault.encrypt(response.token)
                // A run of the previous pairing must not carry on under the new one.
                SyncWorker.cancelAll(this)
                syncStore.clear()
                sent.clear()
                sharedRoutes.clear()
                appState.savePairing(server.toString(), sealed)
                Notifier.clearProblem(this)
                SyncWorker.schedulePeriodic(this)
                // Asks the server what it takes. It reads nothing in Health
                // Connect before the user has seen where the data goes and
                // agreed, also when the last connection left the permissions.
                SyncWorker.syncNow(this, expedited = true)
            }
            PairResult.Ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Unauthorized) {
            PairResult.CodeInvalid
        } catch (e: ApiException.Failed) {
            when (e.code) {
                // 2xx: something answers there, but not HealthLog.
                403, 404, in 200..299 -> PairResult.NotSupported
                // Everything else in the request is the app's own, so it is the code that has another form.
                422 -> PairResult.CodeInvalid
                else -> PairResult.ServerError(e.code)
            }
        } catch (e: ApiException.RetryLater) {
            PairResult.ServerError(e.code)
        } catch (e: ApiException.Offline) {
            PairResult.NoConnection(SyncError.forConnection(e.certificate, Connectivity.now(this).online))
        } catch (e: Exception) {
            PairResult.Failed
        }
    }

    private val offers = MutableStateFlow<String?>(null)

    /** What kept the server from saying what it takes, one of [SyncError]. */
    val offerProblem: StateFlow<String?> = offers.asStateFlow()
    private var asking: Job? = null

    /**
     * Asks the server what it takes, for the screen where the user chooses. A
     * run does the same, but it may have to wait for Wi-Fi. A question still
     * open is dropped: it may be to the server of the connection before.
     */
    fun askOffer() {
        asking?.cancel()
        offers.value = null
        asking = scope.launch { offers.value = offer() }
    }

    /** Null when the server has answered, else the problem. */
    internal suspend fun offer(): String? {
        val pairing = appState.pairing() ?: return SyncError.RESTORED
        return try {
            val state = api.state(pairing.server.toHttpUrl(), pairing.token)
            appState.recordOffer(pairing.id, state)
            if (RecordKinds.useful(state).isEmpty()) SyncError.SERVER_REFUSED else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SyncWorker.problem(e, Connectivity.now(this).online) ?: SyncError.SERVER_REFUSED
        }
    }

    /** Forgets the connection, and drops an attempt at another one that is still at work: it must not bring the phone back. */
    suspend fun disconnect() {
        pairing?.cancel()
        asking?.cancel()
        attempts.value = null
        storing.withLock {
            SyncWorker.cancelAll(this)
            syncStore.clear()
            sent.clear()
            sharedRoutes.clear()
            appState.clear()
        }
    }
}
