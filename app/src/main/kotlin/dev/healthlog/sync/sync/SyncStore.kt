package dev.healthlog.sync.sync

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import dev.healthlog.sync.api.WireJson
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.serialization.Serializable

/**
 * Per-type sync progress. Times are epoch milliseconds.
 *
 * The change token moves only after the server answered 2xx for everything
 * read with the previous one. The backfill walks backwards from [backfillCursor]
 * to [backfillFloor] in windows; [backfillPageToken] resumes a window
 * that a run left half done. [backfillSent] counts what the backfill handed
 * to the server, for the progress list of the first import.
 *
 * [stored] and [skipped] count what the server answered for the backfill's
 * items: held (new, updated or unchanged), or not stored with its reason.
 * [counted] says they cover the type's whole backfill; an import begun by an
 * app version that did not count yet has only part of it.
 *
 * A history can be read a second time, from the top or from further down
 * ([again]); the change token stays, so no change or deletion is missed
 * meanwhile. [modifiedSince] is set when that is because the change token
 * expired: only records written since then go out, and the counts stay those
 * of the first import. [missingBelow] is set when a window was read without
 * the history permission: from there down the history may have gaps.
 * [rereadKey] is the server's last request to read the type again that was
 * acted on, stored together with the history it opened, and [rereadFrom] how
 * far down that read goes while it is open; its records are not counted either.
 * [ownFrom] is where this phone's history starts ([ownStart]), kept when a
 * second read ends elsewhere.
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
    val backfillSent: Long = 0,
    val counted: Boolean = false,
    val stored: Long = 0,
    val skipped: Map<String, Long> = emptyMap(),
    /** Long records of which the server holds only a part; neither in [stored] nor in [skipped]. */
    val partial: Long = 0,
    /**
     * Screen time only ([SyncEngine.SCREEN_TIME_STATE]): the last local day the
     * server has whole, `YYYY-MM-DD`, and whether it went with app names.
     */
    val completeThrough: String? = null,
    val appLevel: Boolean = false,
    val modifiedSince: Long? = null,
    val missingBelow: Long? = null,
    val ownFrom: Long? = null,
    /** Summed types only: the local days, `YYYY-MM-DD`, the change log touched up to [changesToken] and that are still to be counted. */
    val daysToCount: Set<String> = emptySet(),
    /** Workouts only ([SyncEngine.WORKOUT_FOLLOW_STATE]): the sessions sent lately, by id. */
    val sessions: Map<String, SentSession> = emptyMap(),
    /** Workouts only: the sessions whose GPS track is still to come, by id, with their start. */
    val openRoutes: Map<String, Long> = emptyMap(),
    /**
     * Workouts only ([SyncEngine.WORKOUT_DETAIL_STATE]): the types their detail
     * could be read from in the last run; null from a version that did not say.
     */
    val detailTypes: Set<String>? = null,
    val rereadKey: String? = null,
    val rereadFrom: Long? = null,
) {
    /**
     * Where this phone's own history of the type starts; what the server holds
     * from before came from elsewhere. A type that was empty when the phone was
     * paired had no start in released versions, and one whose import has not
     * begun has none yet: for both it is the cursor, the day after pairing.
     */
    val ownStart: Long? get() = ownFrom ?: backfillFloor ?: backfillCursor

    /** This state with the history from [cursor] down to be read once more. */
    fun again(cursor: Long): TypeState = copy(
        backfillCursor = cursor,
        backfillFloor = null,
        backfillPageToken = null,
        backfillWindowStart = null,
        backfillDone = false,
        modifiedSince = null,
        rereadFrom = null,
        ownFrom = ownStart,
    )

    /** This state with its counts at zero, for a history read again as a whole. */
    fun uncounted(): TypeState = copy(backfillSent = 0, counted = false, stored = 0, skipped = emptyMap(), partial = 0)

    /** This state with [added] counted on top; unchanged without it. */
    fun counting(added: Tally?): TypeState {
        if (added == null) return this
        val sum = Tally(stored, skipped, partial) + added
        return copy(stored = sum.stored, skipped = sum.skipped, partial = sum.partial)
    }
}

/** A workout the server has: a hash of the detail it went with, and when that was last compared with Health Connect. */
@Serializable
data class SentSession(val hash: Int, val checkedAt: Long)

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

/**
 * For a file that does not parse any more, after a full disk for instance.
 * Without it every read of the file fails, and the app with it, until the user
 * clears its data. Starting over costs an import. The file with the pairing
 * has a handler of its own, [dev.healthlog.sync.connectAgain].
 */
internal val startOver = ReplaceFileCorruptionHandler<Preferences> { emptyPreferences() }

private val Context.syncDataStore by preferencesDataStore(name = "sync_state", corruptionHandler = startOver)
private val Context.followDataStore by preferencesDataStore(name = "workout_follow", corruptionHandler = startOver)

/**
 * DataStore-backed: one JSON value per type, written atomically. A DataStore
 * writes its whole file on every change, and the list of open GPS tracks can
 * hold years of workouts, so it has a file of its own.
 */
class DataStoreSyncStore(private val context: Context) : SyncStore {
    private fun key(type: String) = stringPreferencesKey("type:$type")

    private fun file(type: String) =
        if (type.substringAfterLast('/') == SyncEngine.WORKOUT_FOLLOW_STATE) context.followDataStore else context.syncDataStore

    override suspend fun load(type: String): TypeState {
        val raw = file(type).data.first()[key(type)] ?: return TypeState()
        return runCatching { WireJson.decodeFromString(TypeState.serializer(), raw) }.getOrDefault(TypeState())
    }

    override suspend fun save(type: String, state: TypeState) {
        file(type).edit { it[key(type)] = WireJson.encodeToString(TypeState.serializer(), state) }
    }

    override suspend fun all(): Map<String, TypeState> = states().first() + followed().first()

    /** The progress of every type, as it changes. */
    fun states(): Flow<Map<String, TypeState>> = states(context.syncDataStore)

    /** The workouts sent lately and those with an open GPS track, as they change. */
    fun followed(): Flow<Map<String, TypeState>> = states(context.followDataStore)

    private fun states(file: DataStore<Preferences>): Flow<Map<String, TypeState>> = file.data.map { p ->
        p.asMap().mapNotNull { (k, v) ->
            val name = k.name.removePrefix("type:")
            runCatching { name to WireJson.decodeFromString(TypeState.serializer(), v as String) }.getOrNull()
        }.toMap()
        // Written many times a minute during an import, and the screen listens.
    }.flowOn(Dispatchers.Default)

    override suspend fun clear() {
        context.syncDataStore.edit { it.clear() }
        context.followDataStore.edit { it.clear() }
    }
}

/**
 * Sync progress of one pairing. A run that is still going when the user
 * disconnects or pairs with another account writes into its own, stale scope
 * and can never move the tokens or the backfill of the new pairing. [clear]
 * removes every scope.
 */
class ScopedSyncStore(private val inner: SyncStore, private val scope: String) : SyncStore {
    override suspend fun load(type: String) = inner.load("$scope/$type")
    override suspend fun save(type: String, state: TypeState) = inner.save("$scope/$type", state)
    override suspend fun all(): Map<String, TypeState> = of(inner.all(), scope)
    override suspend fun clear() = inner.clear()

    companion object {
        /** The states of [scope] among [states] of every scope, keyed by type. */
        fun of(states: Map<String, TypeState>, scope: String): Map<String, TypeState> =
            states.filterKeys { it.startsWith("$scope/") }.mapKeys { it.key.removePrefix("$scope/") }
    }
}
