package dev.healthlog.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.RunEntry
import dev.healthlog.sync.sync.RunLog
import dev.healthlog.sync.sync.SourceSeen
import dev.healthlog.sync.sync.SyncEngine
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

class RunLogTest {
    private val zone = ZoneOffset.UTC
    private val day = 86_400_000L
    private val now = Instant.parse("2026-12-09T12:00:00Z").toEpochMilli()

    @Test
    fun `the history keeps the newest runs first and drops the oldest`() {
        var runs = emptyList<RunEntry>()
        repeat(RunLog.MAX_RUNS + 5) { runs = RunLog.append(runs, RunEntry(at = it.toLong(), firstImport = false, sent = 1, stored = 1)) }
        assertEquals(RunLog.MAX_RUNS, runs.size)
        assertEquals((RunLog.MAX_RUNS + 4).toLong(), runs.first().at)
    }

    @Test
    fun `an app's newest record only moves forward, and a future one counts as now`() {
        val first = RunLog.mergeSources(emptyMap(), mapOf("app" to now - day), now, zone)
        val back = RunLog.mergeSources(first, mapOf("app" to now - 5 * day), now, zone)
        assertEquals(now - day, back["app"]!!.newest)
        val ahead = RunLog.mergeSources(back, mapOf("app" to now + 3 * day), now, zone)
        assertEquals(now, ahead["app"]!!.newest)
    }

    @Test
    fun `an app that wrote daily and stopped two days ago is named, an occasional one is not`() {
        var known = emptyMap<String, SourceSeen>()
        for (d in 9 downTo 3) known = RunLog.mergeSources(known, mapOf("daily" to now - d * day), now, zone)
        known = RunLog.mergeSources(known, mapOf("rare" to now - 9 * day), now, zone)
        known = RunLog.mergeSources(known, mapOf("rare" to now - 3 * day), now, zone)
        known = RunLog.mergeSources(known, mapOf("fresh" to now - 3_600_000L), now, zone)
        assertEquals(listOf("daily"), RunLog.quiet(known, now, zone).map { it.first })
        // Two weeks on it is no longer missed: a watch that was replaced, say.
        assertEquals(listOf("daily"), RunLog.quiet(known, now + 10 * day, zone).map { it.first })
        assertTrue(RunLog.quiet(known, now + 11 * day, zone).isEmpty())
    }

    @Test
    fun `a daily app quiet for a day only is not named yet`() {
        var known = emptyMap<String, SourceSeen>()
        for (d in 7 downTo 1) known = RunLog.mergeSources(known, mapOf("daily" to now - d * day), now, zone)
        assertTrue(RunLog.quiet(known, now, zone).isEmpty())
    }

    private class OneRecord(val records: List<SourceRecord>) : HealthSource {
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) =
            ChangesPage(records, emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) = RecordsPage(emptyList(), null)
        override suspend fun earliest(kind: RecordKind): Instant? = null
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<dev.healthlog.sync.api.WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<dev.healthlog.sync.api.WireAggregate>()
    }

    @Test
    fun `a run reports what the server did with everything it sent, and the newest record per app`() = runTest {
        val clock = Instant.ofEpochMilli(now)
        val records = listOf(
            SourceRecord(WireRecord(type = "WeightRecord", id = "a", dataOrigin = "com.samsung.shealth", time = "2026-12-08T07:00:00Z")),
            SourceRecord(WireRecord(type = "WeightRecord", id = "b", dataOrigin = "com.samsung.shealth", time = "2026-12-09T07:00:00Z")),
            SourceRecord(WireRecord(type = "WeightRecord", id = "c", dataOrigin = "com.withings.wiscale2", time = "2026-12-07T07:00:00Z")),
        )
        val answer: suspend (dev.healthlog.sync.sync.Batch) -> BatchResponse? = { b ->
            BatchResponse(
                results = b.records.indices.map {
                    if (it == 2) ItemResult("record", it, "skipped", "same_reading_other_source") else ItemResult("record", it, "inserted")
                },
            )
        }
        val weight = RecordKinds.byName("WeightRecord")!!
        val store = InMemorySyncStore().apply {
            save("WeightRecord", dev.healthlog.sync.sync.TypeState(changesToken = "t", backfillDone = true, counted = true))
        }
        val server = StateResponse(wantedTypes = listOf("WeightRecord"))
        val result = SyncEngine(OneRecord(records), store, answer, { clock }, zone)
            .run(listOf(weight), server, clock.plus(Duration.ofHours(1)))

        assertEquals(2L, result.answered.stored)
        assertEquals(mapOf("same_reading_other_source" to 1L), result.answered.skipped)
        assertEquals(Instant.parse("2026-12-09T07:00:00Z").toEpochMilli(), result.sources["com.samsung.shealth"])
        assertEquals(Instant.parse("2026-12-07T07:00:00Z").toEpochMilli(), result.sources["com.withings.wiscale2"])
    }
}
