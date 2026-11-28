package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException

/**
 * Keeps one malformed record from blocking the sync for good.
 *
 * When the server refuses a batch as a whole (413, or 422 for a batch too large or malformed), the same batch
 * would come back on every run and the change token would never move. Instead
 * the batch is halved and each half sent again, down to single items. A single
 * item the server still refuses is dropped and counted, so it costs one record,
 * not the whole type.
 *
 * Two limits keep a server-wide problem (a broken deploy, a contract change)
 * from turning into silent data loss: items are only dropped after the server
 * has accepted at least one batch in this run, and never more than
 * [maxDropped] per run. Past either limit the refusal is thrown as it came.
 */
class RefusalBrake(
    private val send: suspend (Batch) -> Unit,
    private val maxDropped: Int = 50,
) {
    var dropped = 0
        private set
    private var accepted = false

    suspend fun send(batch: Batch) {
        try {
            send.invoke(batch)
            accepted = true
        } catch (e: ApiException.Failed) {
            if (e.code !in SPLITTABLE) throw e
            if (batch.size > 1) {
                val (first, second) = batch.halves()
                send(first)
                send(second)
                return
            }
            if (!accepted || dropped >= maxDropped) throw e
            dropped++
        }
    }

    companion object {
        val SPLITTABLE = setOf(413, 422)
    }
}

val Batch.size get() = records.size + aggregates.size + deletes.size

/** Two batches with about half the items each, records first, then totals, then deletions. */
fun Batch.halves(): Pair<Batch, Batch> {
    val items: List<Any> = records + aggregates + deletes
    val cut = items.size / 2
    fun part(list: List<Any>) = Batch(
        records = list.filterIsInstance<dev.healthlog.sync.api.WireRecord>(),
        aggregates = list.filterIsInstance<dev.healthlog.sync.api.WireAggregate>(),
        deletes = list.filterIsInstance<String>(),
        phase = phase,
    )
    return part(items.subList(0, cut)) to part(items.subList(cut, items.size))
}
