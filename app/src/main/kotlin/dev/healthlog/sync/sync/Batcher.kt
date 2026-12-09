package dev.healthlog.sync.sync

import dev.healthlog.sync.api.Limits
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.SourceRecord

/** What one flush hands to the server. */
data class Batch(
    val records: List<WireRecord>,
    val aggregates: List<WireAggregate>,
    val deletes: List<String>,
    /** [Phase.LIVE] for the change log, [Phase.BACKFILL] for the first import. */
    val phase: String = Phase.LIVE,
)

/** The same batch without the devices' maker and model, for a server that doesn't take them. */
fun Batch.withoutOrigin(): Batch =
    if (records.none { it.device != null }) this else copy(records = records.map { it.copy(device = null) })

/**
 * The same batch without how records came about and without session titles
 * and notes, for a server before `record-detail` (1.50), which refuses them.
 */
fun Batch.withoutDetail(): Batch =
    if (records.none { it.recordingMethod != null || it.title != null || it.notes != null }) {
        this
    } else {
        copy(records = records.map { it.copy(recordingMethod = null, title = null, notes = null) })
    }

/**
 * The same batch without an exercise session's sums, heart-rate curve and
 * route, for a server before `workout-detail` (1.51), which refuses them.
 */
fun Batch.withoutWorkoutDetail(): Batch {
    val session = { r: WireRecord -> r.type == RecordEncoder.EXERCISE }
    if (records.none { session(it) && (it.totals != null || it.route != null || it.samples != null) }) return this
    return copy(records = records.map { if (session(it)) it.copy(totals = null, route = null, samples = null) else it })
}

/**
 * Collects items and sends them in batches that stay inside the server's
 * limits: item count, heart-rate samples and body size. One batch is in flight
 * at a time; [send] throws on failure, and nothing collected after that is
 * sent.
 *
 * Items of several types share a batch. What has to wait for the server's
 * answer (a type's stored progress) goes in [afterSent] and runs once every
 * item added before it has been accepted.
 */
class Batcher(
    private val limits: Limits,
    private val send: suspend (Batch) -> Unit,
) {
    /** Set by the engine between the change log and the backfill, with nothing pending. */
    var phase: String = Phase.LIVE

    private val records = mutableListOf<WireRecord>()
    private val aggregates = mutableListOf<WireAggregate>()
    private val deletes = mutableListOf<String>()
    private var samples = 0
    private var bytes = 0
    private val waiting = mutableListOf<suspend () -> Unit>()

    // Leave room for the envelope and the keys around the items.
    private val byteBudget get() = (limits.maxBytes * 0.9).toInt()
    private val count get() = records.size + aggregates.size + deletes.size

    /**
     * A heart-rate series with more samples than one batch takes (a workout
     * with a reading every second) goes out in parts: records with the same
     * id, times and origin, each with at most `maxSamples` samples. The server
     * keys its rows by record id and sample time, so the parts join up there.
     * Sent whole, the server would refuse it as too large every time.
     *
     * @return what was queued for [record]: the record, or its parts.
     */
    suspend fun add(record: SourceRecord): List<WireRecord> {
        val series = record.wire.samples
        val max = limits.maxSamples.coerceAtLeast(1)
        // Only a heart-rate series goes in parts; a session's curve is capped and goes whole.
        if (series == null || series.size <= max || record.wire.type != "HeartRateRecord") return listOf(addOne(record))
        return series.chunked(max).map { addOne(SourceRecord(record.wire.copy(samples = it), it.size)) }
    }

    private suspend fun addOne(record: SourceRecord): WireRecord {
        val size = utf8Size(WireJson.encodeToString(WireRecord.serializer(), record.wire)) + 1
        makeRoom(size, record.samples)
        records += record.wire
        samples += record.samples
        bytes += size
        return record.wire
    }

    suspend fun add(aggregate: WireAggregate) {
        val size = utf8Size(WireJson.encodeToString(WireAggregate.serializer(), aggregate)) + 1
        makeRoom(size, 0)
        aggregates += aggregate
        bytes += size
    }

    suspend fun delete(id: String) {
        val size = id.length + 3
        makeRoom(size, 0)
        deletes += id
        bytes += size
    }

    /**
     * Runs [action] once the server has accepted every item added so far: at
     * once when none is waiting, else after the flush that sends the last of
     * them. A failed send drops it, so progress never moves past items the
     * server did not take. Actions run in the order they were given.
     */
    suspend fun afterSent(action: suspend () -> Unit) {
        if (count == 0) action() else waiting += action
    }

    suspend fun flush() {
        if (count == 0) return
        val batch = Batch(records.toList(), aggregates.toList(), deletes.toList(), phase)
        send(batch)
        records.clear(); aggregates.clear(); deletes.clear()
        samples = 0; bytes = 0
        // Every waiting action was given after items this batch carried, or
        // after items of an earlier batch: all of them are on the server now.
        val ready = waiting.toList()
        waiting.clear()
        ready.forEach { it() }
    }

    private suspend fun makeRoom(size: Int, newSamples: Int) {
        val full = count + 1 > limits.maxItems ||
            samples + newSamples > limits.maxSamples ||
            bytes + size > byteBudget
        // An item bigger than a whole batch still goes out, on its own.
        if (full && count > 0) flush()
    }
}

/**
 * Bytes on the wire: the server's body limit counts UTF-8 bytes, and a note in
 * Chinese or with emoji takes up to three or four bytes a character.
 */
internal fun utf8Size(json: String): Int = json.encodeToByteArray().size
