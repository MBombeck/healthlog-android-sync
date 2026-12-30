package dev.healthlog.sync.sync

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json

/**
 * What this phone sent for one day total or one meal. [acked] is what the
 * server confirmed last: a total as a number, a meal as the mark the server
 * gave it. [open] went out after that without an answer, oldest first: totals,
 * or a meal's content.
 */
data class Sent(val acked: String? = null, val open: List<String> = emptyList())

/**
 * What this phone sent, by kind (a day total's metric, or the meals' record
 * type) and id (the day, or the record's id). The server lets only the phone
 * that sent a total or a meal make it smaller, so this must never reach
 * another phone: the app leaves all its data out of backups and transfers.
 */
interface SentLedger {
    suspend fun load(kind: String, ids: Collection<String>): Map<String, Sent>

    /** An id with null is forgotten. */
    suspend fun save(kind: String, items: Map<String, Sent?>)
    suspend fun forget(kind: String)
}

class InMemorySentLedger : SentLedger {
    private val rows = mutableMapOf<Pair<String, String>, Sent>()

    override suspend fun load(kind: String, ids: Collection<String>) =
        ids.mapNotNull { id -> rows[kind to id]?.let { id to it } }.toMap()

    override suspend fun save(kind: String, items: Map<String, Sent?>) =
        items.forEach { (id, sent) -> if (sent == null) rows -= kind to id else rows[kind to id] = sent }

    override suspend fun forget(kind: String) {
        rows.keys.removeAll { it.first == kind }
    }
}

/**
 * One row per day total and meal. Years of them add up to tens of thousands,
 * and a DataStore writes its whole file on every change. A damaged file is
 * deleted by Android and starts empty, which only means that nothing can be
 * made smaller until it was sent again.
 */
class SentDatabase(context: Context) : SQLiteOpenHelper(context, "sent.db", null, 1) {
    override fun onCreate(db: SQLiteDatabase) = db.execSQL(
        "CREATE TABLE sent (scope TEXT NOT NULL, kind TEXT NOT NULL, id TEXT NOT NULL, acked TEXT, open TEXT, " +
            "PRIMARY KEY (scope, kind, id)) WITHOUT ROWID",
    )

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = Unit

    suspend fun clear() = withContext(Dispatchers.IO) {
        writableDatabase.delete("sent", null, null)
        Unit
    }

    /** The part of one pairing, for the same reason as in [ScopedSyncStore]. */
    fun of(scope: String): SentLedger = Scoped(scope)

    private inner class Scoped(private val scope: String) : SentLedger {
        override suspend fun load(kind: String, ids: Collection<String>): Map<String, Sent> = transaction {
            buildMap {
                for (id in ids) {
                    rawQuery("SELECT acked, open FROM sent WHERE scope = ? AND kind = ? AND id = ?", arrayOf(scope, kind, id)).use { c ->
                        if (c.moveToNext()) put(id, Sent(c.getString(0), c.getString(1)?.let { Json.decodeFromString(strings, it) }.orEmpty()))
                    }
                }
            }
        }

        override suspend fun save(kind: String, items: Map<String, Sent?>) = transaction {
            for ((id, sent) in items) {
                if (sent == null) {
                    delete("sent", "scope = ? AND kind = ? AND id = ?", arrayOf(scope, kind, id))
                    continue
                }
                val row = ContentValues().apply {
                    put("scope", scope)
                    put("kind", kind)
                    put("id", id)
                    put("acked", sent.acked)
                    put("open", sent.open.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(strings, it) })
                }
                insertWithOnConflict("sent", null, row, SQLiteDatabase.CONFLICT_REPLACE)
            }
        }

        override suspend fun forget(kind: String) = transaction {
            delete("sent", "scope = ? AND kind = ?", arrayOf(scope, kind))
            Unit
        }
    }

    private suspend fun <T> transaction(block: SQLiteDatabase.() -> T): T = withContext(Dispatchers.IO) {
        val db = writableDatabase
        db.beginTransaction()
        try {
            db.block().also { db.setTransactionSuccessful() }
        } finally {
            db.endTransaction()
        }
    }

    private companion object {
        val strings = ListSerializer(String.serializer())
    }
}
