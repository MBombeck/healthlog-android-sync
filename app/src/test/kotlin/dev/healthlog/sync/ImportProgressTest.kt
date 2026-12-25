package dev.healthlog.sync

import dev.healthlog.sync.sync.ImportProgress
import dev.healthlog.sync.sync.ScopedSyncStore
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.TypeState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class ImportProgressTest {
    @Test
    fun `one row per type of the run, from its stored state`() {
        val rows = ImportProgress.rows(
            setOf("WeightRecord", "HeartRateRecord", "StepsRecord"),
            mapOf(
                "WeightRecord" to TypeState(backfillDone = true, backfillSent = 731),
                "HeartRateRecord" to TypeState(backfillSent = 48_210),
            ),
        )
        assertEquals(
            listOf(
                TypeProgress("HeartRateRecord", done = false, sent = 48_210),
                // Not started yet: no state, nothing sent.
                TypeProgress("StepsRecord", done = false, sent = 0),
                TypeProgress("WeightRecord", done = true, sent = 731),
            ),
            rows,
        )
    }

    @Test
    fun `types the run no longer reads are left out`() {
        val rows = ImportProgress.rows(
            setOf("WeightRecord"),
            mapOf("WeightRecord" to TypeState(), "SleepSessionRecord" to TypeState(backfillSent = 5)),
        )
        assertEquals(listOf("WeightRecord"), rows.map { it.type })
    }

    @Test
    fun `the list is empty once every type is done`() {
        val states = mapOf("WeightRecord" to TypeState(backfillDone = true), "StepsRecord" to TypeState(backfillDone = true))
        assertTrue(ImportProgress.rows(states.keys, states).isEmpty())
        assertTrue(ImportProgress.rows(emptySet(), emptyMap()).isEmpty())
    }

    @Test
    fun `only the current pairing's states count`() {
        val all = mapOf(
            "old/WeightRecord" to TypeState(backfillDone = true, backfillSent = 9),
            "new/WeightRecord" to TypeState(backfillSent = 2),
        )
        val rows = ImportProgress.rows(setOf("WeightRecord"), ScopedSyncStore.of(all, "new"))
        assertEquals(listOf(TypeProgress("WeightRecord", done = false, sent = 2)), rows)
    }

    @Test
    fun `a counted type carries what the server holds and skipped, one begun before counting does not`() {
        val rows = ImportProgress.rows(
            setOf("WeightRecord", "StepsRecord"),
            mapOf(
                "WeightRecord" to TypeState(backfillDone = true, backfillSent = 731, counted = true, stored = 12, skipped = mapOf("stale" to 719L)),
                "StepsRecord" to TypeState(backfillSent = 40, stored = 3),
            ),
        )
        assertEquals(
            listOf(
                TypeProgress("StepsRecord", done = false, sent = 40),
                TypeProgress("WeightRecord", done = true, sent = 731, stored = 12, skipped = mapOf("stale" to 719L)),
            ),
            rows,
        )
    }

    @Test
    fun `a type is as far as its cursor is between now and its oldest day`() {
        fun read(st: TypeState) = ImportProgress.all(setOf("WeightRecord"), mapOf("WeightRecord" to st), now = 1_000).single().read
        assertEquals(0f, read(TypeState()), 0f)
        // The cursor starts at the end of today, which is still to come.
        assertEquals(0f, read(TypeState(backfillCursor = 1_100, backfillFloor = 200)), 0f)
        assertEquals(0.25f, read(TypeState(backfillCursor = 800, backfillFloor = 200)), 0f)
        assertEquals(1f, read(TypeState(backfillCursor = 200, backfillFloor = 200)), 0f)
        assertEquals(1f, read(TypeState(backfillDone = true)), 0f)
        // A history that starts today.
        assertEquals(0f, read(TypeState(backfillCursor = 1_100, backfillFloor = 1_000)), 0f)
    }
}
