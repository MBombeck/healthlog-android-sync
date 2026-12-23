package dev.healthlog.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.SkipGroup
import dev.healthlog.sync.sync.Tally
import dev.healthlog.sync.sync.TypeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test
import java.time.LocalDate

class TallyTest {
    private fun rec(type: String, id: String) = WireRecord(type = type, id = id, dataOrigin = "com.example", time = "2026-12-01T08:00:00Z")

    @Test
    fun `a mixed answer goes to its items by index and kind`() {
        val batch = Batch(
            records = listOf(rec("WeightRecord", "a"), rec("WeightRecord", "b"), rec("HeartRateRecord", "c"), rec("WeightRecord", "d"), rec("WeightRecord", "e")),
            aggregates = listOf(WireAggregate.dayTotal(WireAggregate.STEPS, LocalDate.of(2026, 12, 1), 900.0, null)),
            deletes = listOf("x"),
        )
        val response = BatchResponse(
            results = listOf(
                ItemResult("record", 0, "inserted"),
                ItemResult("record", 1, "unchanged"),
                ItemResult("record", 2, "skipped", "hour_already_raw"),
                ItemResult("record", 3, "rejected", "malformed"),
                ItemResult("record", 4, "updated"),
                ItemResult("aggregate", 0, "updated"),
                ItemResult("delete", 0, "deleted"),
                // An index the batch has no item for is not counted.
                ItemResult("record", 9, "inserted"),
            ),
        )
        val (a, b, c, d, e) = batch.records
        assertEquals(
            listOf(
                a to Tally(stored = 1),
                b to Tally(stored = 1),
                c to Tally(skipped = mapOf("hour_already_raw" to 1L)),
                d to Tally(skipped = mapOf("malformed" to 1L)),
                e to Tally(stored = 1),
                batch.aggregates.single() to Tally(stored = 1),
            ),
            Tally.each(batch, response),
        )
    }

    @Test
    fun `a refusal without a reason is kept under its status`() {
        val batch = Batch(listOf(rec("WeightRecord", "a")), emptyList(), emptyList())
        val answer = Tally.each(batch, BatchResponse(results = listOf(ItemResult("record", 0, "rejected")))).single()
        assertEquals(Tally(skipped = mapOf("rejected" to 1L)), answer.second)
    }

    @Test
    fun `tallies add up reason by reason`() {
        val sum = Tally(2, mapOf("stale" to 1L)) + Tally(3, mapOf("stale" to 2L, "malformed" to 1L))
        assertEquals(Tally(5, mapOf("stale" to 3L, "malformed" to 1L)), sum)
    }

    @Test
    fun `a state saved before the app counted loads with empty counts`() {
        val old = """{"changesToken":"t1","backfillDone":true,"backfillSent":731}"""
        val st = WireJson.decodeFromString(TypeState.serializer(), old)
        assertEquals(731L, st.backfillSent)
        assertFalse(st.counted)
        assertEquals(0L, st.stored)
        assertEquals(emptyMap<String, Long>(), st.skipped)
        val round = WireJson.decodeFromString(TypeState.serializer(), WireJson.encodeToString(TypeState.serializer(), st.copy(counted = true).counting(Tally(4, mapOf("stale" to 1L)))))
        assertEquals(4L, round.stored)
        assertEquals(mapOf("stale" to 1L), round.skipped)
    }

    @Test
    fun `skip reasons fold into a few groups, largest first, the rest as other`() {
        assertEquals(
            listOf(SkipGroup.ALREADY_THERE to 7L, SkipGroup.NOT_USABLE to 2L),
            SkipGroup.summary(mapOf("same_reading_other_source" to 4L, "stale" to 3L, "malformed" to 2L)),
        )
        assertEquals(
            listOf(SkipGroup.ALREADY_THERE to 5L, SkipGroup.OTHER to 4L),
            SkipGroup.summary(mapOf("stale" to 5L, "malformed" to 2L, "deleted_in_healthlog" to 1L, "something_new" to 1L)),
        )
        assertEquals(SkipGroup.OTHER, SkipGroup.of("a_reason_from_a_newer_server"))
        assertEquals(emptyList<Pair<SkipGroup, Long>>(), SkipGroup.summary(mapOf("stale" to 0L)))
    }
}
