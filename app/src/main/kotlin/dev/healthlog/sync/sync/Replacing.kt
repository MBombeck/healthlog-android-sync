package dev.healthlog.sync.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive
import java.time.LocalDate

/**
 * Says with every day total and every meal what this phone sent for it last
 * (`replaces`), for a server that asks for it. Such a server makes a total or
 * a meal smaller only for the phone that names what is stored; a phone that
 * knows half of it cannot replace the whole.
 *
 * What goes out is written to the [ledger] before it is sent and confirmed by
 * the answer. Without an answer nobody knows which of two totals is stored, so
 * both are named. A meal is named by a mark only an answer brings, so there
 * the unanswered content goes out once more, unchanged, before any other.
 *
 * Before [wholeFrom] Health Connect may keep part of a day back, because the
 * history permission is missing. Such a total can fill or raise a day and
 * never lower it.
 *
 * Totals are written down for an older server too, so the phone knows its own
 * by the time the server asks.
 */
class Replacing(
    private val ledger: SentLedger,
    private val server: StateResponse,
    private val wholeFrom: LocalDate?,
    private val send: suspend (Batch) -> BatchResponse?,
) {
    suspend fun send(batch: Batch): BatchResponse? {
        val contents = contents(batch)
        val owed = ledger.load(MEAL, contents.keys)
            .filter { (id, sent) -> sent.open.isNotEmpty() && sent.open.last() != contents[id] }
        if (owed.isNotEmpty()) resend(owed, batch.phase)
        return sendNow(batch)
    }

    /** The meals of [batch] as they will be compared, by id; none for a server that does not ask. */
    private fun contents(batch: Batch): Map<String, String> =
        if (!server.takesMealReplaces) emptyMap() else batch.records.filter { it.type == MEAL }
            .associate { it.id to WireJson.encodeToString(WireRecord.serializer(), it) }

    private suspend fun sendNow(batch: Batch): BatchResponse? {
        val contents = contents(batch)
        val marks = ledger.load(MEAL, contents.keys)
        val totals = batch.aggregates.filter(::isDayTotal).groupBy { it.metric }
        val sums = totals.mapValues { (metric, days) -> ledger.load(metric, days.map { it.day!! }) }

        for ((metric, days) in totals) {
            ledger.save(metric, days.associate { it.day!! to (sums.getValue(metric)[it.day] ?: Sent()).trying(it.value.toString()) })
        }
        ledger.save(MEAL, contents.mapValues { (id, content) -> Sent(marks[id]?.acked, listOf(content)) })

        val answer = send.invoke(
            batch.copy(
                aggregates = if (!server.takesDayTotalReplaces) batch.aggregates else batch.aggregates.map {
                    if (isDayTotal(it)) it.copy(replaces = replaced(it, sums.getValue(it.metric)[it.day])) else it
                },
                records = batch.records.map {
                    if (it.id in contents) it.copy(replaces = marks[it.id]?.acked?.let(::JsonPrimitive) ?: JsonNull) else it
                },
            ),
        ) ?: return null

        val settled = mutableMapOf<String, MutableMap<String, Sent?>>()
        for (result in answer.results) {
            val stored = result.status in STORED
            when (result.kind) {
                "aggregate" -> batch.aggregates.getOrNull(result.index)?.takeIf(::isDayTotal)?.let {
                    // Not stored: what was known before still holds.
                    settled.getOrPut(it.metric, ::mutableMapOf)[it.day!!] =
                        if (stored) Sent(it.value.toString()) else sums.getValue(it.metric)[it.day]
                }
                "record" -> batch.records.getOrNull(result.index)?.takeIf { it.id in contents }?.let {
                    settled.getOrPut(MEAL, ::mutableMapOf)[it.id] = Sent(if (stored) result.state else marks[it.id]?.acked)
                }
                "delete" -> batch.deletes.getOrNull(result.index)?.let { settled.getOrPut(MEAL, ::mutableMapOf)[it] = null }
            }
        }
        settled.forEach { (kind, items) -> ledger.save(kind, items) }
        return answer
    }

    /** The meals whose last content got no answer, once more as they were. */
    private suspend fun resend(owed: Map<String, Sent>, phase: String) {
        val records = owed.values.mapNotNull {
            runCatching { WireJson.decodeFromString(WireRecord.serializer(), it.open.last()) }.getOrNull()
        }
        try {
            if (records.isNotEmpty()) sendNow(Batch(records, emptyList(), emptyList(), phase))
        } catch (e: ApiException.Failed) {
            // Refused as a whole: it was never stored, and must not hold back what the meal is now.
            if (e.code !in RefusalBrake.SPLITTABLE) throw e
            ledger.save(MEAL, owed.mapValues { (_, sent) -> Sent(sent.acked) })
        }
    }

    private fun replaced(total: WireAggregate, sent: Sent?): JsonElement {
        if (sent == null || (wholeFrom != null && LocalDate.parse(total.day) < wholeFrom)) return JsonNull
        val numbers = (listOfNotNull(sent.acked) + sent.open).distinct().map { JsonPrimitive(it.toDouble()) }
        return when (numbers.size) {
            0 -> JsonNull
            1 -> numbers.single()
            else -> JsonArray(numbers)
        }
    }

    companion object {
        const val MEAL = "NutritionRecord"
        private val STORED = setOf("inserted", "updated", "unchanged")

        /** With the confirmed one the server takes four. */
        private const val MOST_OPEN = 3

        /** A sum of Health Connect over a day; screen time has a day and no value. */
        fun isDayTotal(a: WireAggregate): Boolean = a.day != null && a.value != null

        private fun Sent.trying(value: String): Sent =
            if (value == acked) this else copy(open = (open - value + value).takeLast(MOST_OPEN))
    }
}
