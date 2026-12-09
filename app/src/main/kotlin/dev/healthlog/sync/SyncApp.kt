package dev.healthlog.sync

import android.app.Application
import android.os.Build
import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.VersionInfo
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.sync.DataStoreSyncStore
import dev.healthlog.sync.sync.ImportProgress
import dev.healthlog.sync.sync.ScopedSyncStore
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.SyncStore
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

/** The few shared objects, created once. No DI framework needed at this size. */
class SyncApp : Application() {
    val appState by lazy { AppState(this) }
    private val dataStoreSyncStore by lazy { DataStoreSyncStore(this) }
    val syncStore: SyncStore get() = dataStoreSyncStore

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
    val api by lazy { HealthLogApi() }

    sealed interface PairResult {
        data object Ok : PairResult
        data object InvalidServer : PairResult

        /** The server answers but doesn't offer the sync (older than 1.50, or switched off). */
        data object NotSupported : PairResult

        /** The code is unknown, expired or used. */
        data object CodeInvalid : PairResult
        data class Failed(val reason: String) : PairResult
    }

    /** Exchanges the one-time code for a token and starts syncing. */
    suspend fun pair(serverInput: String, code: String): PairResult {
        val server = HealthLogApi.parseServer(serverInput, allowHttp = BuildConfig.DEBUG)
            ?: return PairResult.InvalidServer
        return try {
            if (VersionInfo.SYNC_FEATURE !in api.version(server).features) return PairResult.NotSupported
            fun request(installId: String) = PairRequest(
                code = code.trim(),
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
            // A run of the previous pairing must not carry on under the new one.
            SyncWorker.cancelAll(this)
            syncStore.clear()
            appState.savePairing(server.toString(), response.token)
            SyncWorker.schedulePeriodic(this)
            // Expedited, so the first import gets going even if the user
            // leaves the app right after connecting.
            SyncWorker.syncNow(this, expedited = true)
            PairResult.Ok
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiException.Unauthorized) {
            PairResult.CodeInvalid
        } catch (e: ApiException.Failed) {
            if (e.code == 403 || e.code == 404) PairResult.NotSupported else PairResult.Failed(e.message ?: "HTTP ${e.code}")
        } catch (e: Exception) {
            PairResult.Failed(e.message ?: e.javaClass.simpleName)
        }
    }

    suspend fun disconnect() {
        SyncWorker.cancelAll(this)
        syncStore.clear()
        appState.clear()
    }
}
