package dev.healthlog.sync

import dev.healthlog.sync.api.BatchRequest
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
import org.junit.Assert.assertTrue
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
    fun `a record sent in parts is partly stored when the server refused one of them`() {
        val stored = Tally(stored = 1)
        fun left(reason: String) = Tally(skipped = mapOf(reason to 1L))
        assertEquals(Tally(partial = 1), Tally.once(listOf(stored, left("unwritable"), stored)))
        assertEquals(Tally(partial = 1), Tally.once(listOf(left("malformed"), stored)))
        // Not a refusal: the server has these hours already.
        assertEquals(stored, Tally.once(listOf(stored, left("folded_window"))))
        assertEquals(left("unwritable"), Tally.once(listOf(left("unwritable"), left("unwritable"))))
        assertEquals(Tally(2, emptyMap(), 3), Tally(1, emptyMap(), 1) + Tally(1, emptyMap(), 2))
        val st = TypeState(counted = true).counting(Tally(stored = 4, partial = 1))
        assertEquals(4L to 1L, st.stored to st.partial)
        assertEquals(0L, st.uncounted().partial)
    }

    @Test
    fun `an item of which the server refused some rows is partly stored, whatever its status says`() {
        fun tally(result: String): Tally {
            val answer = WireJson.decodeFromString(BatchResponse.serializer(), """{"results":[{"kind":"record","index":0,$result}]}""")
            val batch = Batch(listOf(rec("BloodPressureRecord", "a")), emptyList(), emptyList())
            assertTrue("final, so not sent again", answer.settled(BatchRequest("live", batch.records)))
            assertFalse(answer.unwritten)
            return Tally.each(batch, answer).single().second
        }
        val refused = """"refusedRows":{"count":1,"reason":"unwritable"}"""
        for (status in listOf("inserted", "updated", "unchanged")) {
            assertEquals(status, Tally(partial = 1), tally(""""status":"$status",$refused"""))
            assertEquals("a server before 1.51", Tally(stored = 1), tally(""""status":"$status""""))
        }
        // Nothing of it is stored, so it stays skipped, once.
        assertEquals(Tally(skipped = mapOf("unwritable" to 1L)), tally(""""status":"skipped","reason":"unwritable",$refused"""))
    }

    @Test
    fun `a workout stored without its track or curve is partly stored`() {
        fun tally(result: String) = Tally.each(
            Batch(listOf(rec("ExerciseSessionRecord", "a")), emptyList(), emptyList()),
            WireJson.decodeFromString(BatchResponse.serializer(), """{"results":[{"kind":"record","index":0,$result}]}"""),
        ).single().second
        for (status in listOf("inserted", "updated", "unchanged")) {
            assertEquals(status, Tally(partial = 1), tally(""""status":"$status","reason":"invalid_route","omitted":["route"]"""))
        }
        assertEquals(Tally(stored = 1), tally(""""status":"inserted""""))
    }

    @Test
    fun `a record sent in parts is partly stored when the server refused rows of one of them`() {
        assertEquals(Tally(partial = 1), Tally.once(listOf(Tally(stored = 1), Tally(partial = 1))))
        assertEquals(Tally(partial = 1), Tally.once(listOf(Tally(partial = 1), Tally(partial = 1))))
        assertEquals(Tally(partial = 1), Tally.once(listOf(Tally(partial = 1))))
        assertEquals(Tally(partial = 1), Tally.once(listOf(Tally(skipped = mapOf("folded_window" to 1L)), Tally(partial = 1))))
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
    fun `every reason HealthLog names has a group`() {
        // HC_SKIP_REASONS of HealthLog 1.51.
        val reasons = """
            same_reading_other_source same_instant_exists profile_height_set hour_already_raw folded_window stale
            day_logged_elsewhere heavier_flow_same_day deleted_in_healthlog excluded deleted type_not_wanted
            cycle_module_off nutrients_module_off skipped_package out_of_range malformed no_value unknown_stage
            out_of_bed unmapped_stage meal_record unit_mismatch unknown_nutrient value_out_of_range time_invalid
            empty unwritable write_failed upsert_failed
        """.trim().split(Regex("\\s+"))
        assertEquals(emptyList<String>(), reasons.filter { SkipGroup.of(it) == SkipGroup.OTHER })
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
        assertEquals(
            "what is missing on the server is never folded away",
            listOf(SkipGroup.NOT_SAVED to 1L, SkipGroup.ALREADY_THERE to 5L, SkipGroup.OTHER to 3L),
            SkipGroup.summary(mapOf("stale" to 5L, "malformed" to 2L, "deleted" to 1L, "unwritable" to 1L)),
        )
        assertEquals(6L, SkipGroup.notSaved(mapOf("stale" to 5L, "unwritable" to 1L, "write_failed" to 2L, "upsert_failed" to 3L)))
        assertEquals(SkipGroup.OTHER, SkipGroup.of("a_reason_from_a_newer_server"))
        assertEquals(emptyList<Pair<SkipGroup, Long>>(), SkipGroup.summary(mapOf("stale" to 0L)))
    }
}
