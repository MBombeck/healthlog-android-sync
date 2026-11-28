package dev.healthlog.sync

import android.app.Application
import android.os.Build
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.PairRequest
import dev.healthlog.sync.sync.DataStoreSyncStore
import dev.healthlog.sync.sync.SyncStore
import dev.healthlog.sync.sync.SyncWorker
import kotlinx.coroutines.CancellationException

/** The few shared objects, created once. No DI framework needed at this size. */
class SyncApp : Application() {
    val appState by lazy { AppState(this) }
    val syncStore: SyncStore by lazy { DataStoreSyncStore(this) }
    val api by lazy { HealthLogApi() }

    sealed interface PairResult {
        data object Ok : PairResult
        data object InvalidServer : PairResult
        data class Failed(val reason: String) : PairResult
    }

    /** Exchanges the one-time code for a token and starts syncing. */
    suspend fun pair(serverInput: String, code: String): PairResult {
        val server = HealthLogApi.parseServer(serverInput, allowHttp = BuildConfig.DEBUG)
            ?: return PairResult.InvalidServer
        return try {
            val response = api.pair(
                server,
                PairRequest(
                    code = code.trim(),
                    installId = appState.installId(),
                    deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}",
                    appVersion = BuildConfig.VERSION_NAME,
                ),
            )
            // A run of the previous pairing must not carry on under the new one.
            SyncWorker.cancelAll(this)
            syncStore.clear()
            appState.savePairing(server.toString(), response.token)
            SyncWorker.schedulePeriodic(this)
            SyncWorker.syncNow(this)
            PairResult.Ok
        } catch (e: CancellationException) {
            throw e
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
