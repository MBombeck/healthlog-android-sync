package dev.healthlog.sync

import android.content.Context
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.healthlog.sync.auth.TokenVault
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.UUID

/** What the status screen shows. Error texts are codes, the UI words them. */
data class Status(
    val paired: Boolean,
    val server: String?,
    val lastSuccessAt: Long?,
    val lastError: String?,
    val lastSent: Int,
    val backfillPending: Boolean,
)

object SyncError {
    const val UNAUTHORIZED = "unauthorized"
    const val OFFLINE = "offline"
    const val SERVER = "server"
    const val NO_PERMISSION = "no_permission"
    const val NO_BACKGROUND = "no_background"
    const val HEALTH_CONNECT_UNAVAILABLE = "health_connect_unavailable"
    const val APP_TOO_OLD = "app_too_old"
}

private val Context.appDataStore by preferencesDataStore(name = "app")

/** Pairing, install id and the last run's outcome. */
class AppState(private val context: Context) {
    private object Keys {
        val server = stringPreferencesKey("server")
        val sealedToken = stringPreferencesKey("token")
        val installId = stringPreferencesKey("install_id")
        val lastSuccessAt = longPreferencesKey("last_success_at")
        val lastError = stringPreferencesKey("last_error")
        val lastSent = intPreferencesKey("last_sent")
        val backfillPending = intPreferencesKey("backfill_pending")
    }

    val status: Flow<Status> = context.appDataStore.data.map(::toStatus)

    private fun toStatus(p: Preferences) = Status(
        paired = p[Keys.sealedToken] != null,
        server = p[Keys.server],
        lastSuccessAt = p[Keys.lastSuccessAt],
        lastError = p[Keys.lastError],
        lastSent = p[Keys.lastSent] ?: 0,
        backfillPending = (p[Keys.backfillPending] ?: 1) == 1,
    )

    suspend fun installId(): String {
        context.appDataStore.data.first()[Keys.installId]?.let { return it }
        val id = UUID.randomUUID().toString()
        context.appDataStore.edit { it[Keys.installId] = id }
        return id
    }

    suspend fun pairing(): Pair<String, String>? {
        val p = context.appDataStore.data.first()
        val server = p[Keys.server] ?: return null
        val token = p[Keys.sealedToken]?.let(TokenVault::decrypt) ?: return null
        return server to token
    }

    suspend fun savePairing(server: String, token: String) {
        val sealed = TokenVault.encrypt(token)
        context.appDataStore.edit {
            it[Keys.server] = server
            it[Keys.sealedToken] = sealed
            it.remove(Keys.lastError)
        }
    }

    suspend fun recordSuccess(at: Long, sent: Int, backfillPending: Boolean) {
        context.appDataStore.edit {
            it[Keys.lastSuccessAt] = at
            it[Keys.lastSent] = sent
            it[Keys.backfillPending] = if (backfillPending) 1 else 0
            it.remove(Keys.lastError)
        }
    }

    suspend fun recordError(code: String) {
        context.appDataStore.edit { it[Keys.lastError] = code }
    }

    /** Forget token, server and sync progress. Data on the server stays. */
    suspend fun clear() {
        context.appDataStore.edit {
            val installId = it[Keys.installId]
            it.clear()
            if (installId != null) it[Keys.installId] = installId
        }
        TokenVault.deleteKey()
    }
}
