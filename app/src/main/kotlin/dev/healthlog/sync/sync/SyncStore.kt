package dev.healthlog.sync.sync

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.healthlog.sync.api.WireJson
import kotlinx.coroutines.flow.first
import kotlinx.serialization.Serializable

/**
 * Per-type sync progress. Times are epoch milliseconds.
 *
 * The change token moves only after the server answered 2xx for everything
 * read with the previous one. The backfill walks backwards from [backfillCursor]
 * to [backfillFloor] in weekly windows; [backfillPageToken] resumes a window
 * that a run left half done.
 */
@Serializable
data class TypeState(
    val changesToken: String? = null,
    val lastSyncedAt: Long? = null,
    val backfillCursor: Long? = null,
    val backfillFloor: Long? = null,
    val backfillPageToken: String? = null,
    val backfillWindowStart: Long? = null,
    val backfillDone: Boolean = false,
)

interface SyncStore {
    suspend fun load(type: String): TypeState
    suspend fun save(type: String, state: TypeState)
    suspend fun all(): Map<String, TypeState>
    suspend fun clear()
}

class InMemorySyncStore : SyncStore {
    private val states = mutableMapOf<String, TypeState>()
    override suspend fun load(type: String) = states[type] ?: TypeState()
    override suspend fun save(type: String, state: TypeState) { states[type] = state }
    override suspend fun all(): Map<String, TypeState> = states.toMap()
    override suspend fun clear() = states.clear()
}

private val Context.syncDataStore by preferencesDataStore(name = "sync_state")

/** DataStore-backed: one JSON value per type, written atomically. */
class DataStoreSyncStore(private val context: Context) : SyncStore {
    private fun key(type: String) = stringPreferencesKey("type:$type")

    override suspend fun load(type: String): TypeState {
        val raw = context.syncDataStore.data.first()[key(type)] ?: return TypeState()
        return runCatching { WireJson.decodeFromString(TypeState.serializer(), raw) }.getOrDefault(TypeState())
    }

    override suspend fun save(type: String, state: TypeState) {
        context.syncDataStore.edit { it[key(type)] = WireJson.encodeToString(TypeState.serializer(), state) }
    }

    override suspend fun all(): Map<String, TypeState> =
        context.syncDataStore.data.first().asMap().mapNotNull { (k, v) ->
            val name = k.name.removePrefix("type:")
            runCatching { name to WireJson.decodeFromString(TypeState.serializer(), v as String) }.getOrNull()
        }.toMap()

    override suspend fun clear() {
        context.syncDataStore.edit { it.clear() }
    }
}

/**
 * Sync progress of one pairing. A run that is still going when the user
 * disconnects or pairs with another account writes into its own, stale scope
 * and can never move the tokens or the backfill of the new pairing. [clear]
 * removes every scope.
 */
class ScopedSyncStore(private val inner: SyncStore, private val scope: String) : SyncStore {
    private val prefix = "$scope/"
    override suspend fun load(type: String) = inner.load(prefix + type)
    override suspend fun save(type: String, state: TypeState) = inner.save(prefix + type, state)
    override suspend fun all(): Map<String, TypeState> =
        inner.all().filterKeys { it.startsWith(prefix) }.mapKeys { it.key.removePrefix(prefix) }
    override suspend fun clear() = inner.clear()
}
