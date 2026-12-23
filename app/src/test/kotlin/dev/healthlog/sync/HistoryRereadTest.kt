package dev.healthlog.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.Limits
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.RunResult
import dev.healthlog.sync.sync.SyncEngine
import dev.healthlog.sync.sync.TypeState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** A history that is read more than once: the history permission came later, or the change token expired. And what a deletion does to day totals. */
class HistoryRereadTest {
    private val now = Instant.parse("2026-11-28T12:00:00Z")
    private val far = now.plus(Duration.ofDays(1))
    private val weight = RecordKinds.byName("WeightRecord")!!
    private val steps = RecordKinds.byName("StepsRecord")!!

    /** Health Connect with one record a line. Without the history permission it leaves out what is older than [visibleFrom]. */
    private class Phone : HealthSource {
        val records = mutableListOf<SourceRecord>()
        var visibleFrom: Instant = Instant.EPOCH
        var expired = false
        var page: ChangesPage? = null
        var tokens = 0

        private fun at(r: SourceRecord) = Instant.parse(r.wire.time)
        private fun visible(kind: RecordKind) = records.filter { it.wire.type == kind.name && at(it) >= visibleFrom }

        override suspend fun changesToken(kind: RecordKind) = "t${++tokens}"
        override suspend fun changes(kind: RecordKind, token: String): ChangesPage {
            if (expired) {
                expired = false
                return ChangesPage(emptyList(), emptyList(), token, hasMore = false, expired = true)
            }
            return page?.also { page = null } ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        }
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) =
            RecordsPage(visible(kind).filter { at(it) >= start && at(it) < end }.sortedByDescending(::at), null)
        override suspend fun earliest(kind: RecordKind) = visible(kind).minOfOrNull(::at)
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate): List<WireAggregate> =
            visible(kind).groupBy { at(it).atZone(ZoneOffset.UTC).toLocalDate() }.filterKeys { it in from..to }
                .map { (day, r) -> WireAggregate.dayTotal(HealthConnectSource.dailyMetric(kind)!!.first, day, r.size * 1000.0, null) }
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
    }

    private class Server(var failAt: Int? = null) {
        val batches = mutableListOf<Batch>()
        private var attempts = 0
        suspend fun send(b: Batch): BatchResponse {
            if (++attempts == failAt) throw IllegalStateException("HTTP 503")
            batches += b
            return BatchResponse(
                results = b.records.indices.map { ItemResult("record", it, "inserted") } +
                    b.aggregates.indices.map { ItemResult("aggregate", it, "updated") },
            )
        }
        fun ids() = batches.flatMap { it.records }.map { it.id }
        fun totals() = batches.flatMap { it.aggregates }.associate { it.day!! to it.value!! }
        fun cleared() = batches.flatMap { it.aggregates }.filter { it.cleared == true }.map { it.day!! }
    }

    private fun rec(id: String, at: Instant, kind: RecordKind = weight, written: Instant = at) = SourceRecord(
        WireRecord(id = id, type = kind.name, dataOrigin = "com.example", time = at.toString(), lastModified = written.toString()),
    )

    private suspend fun run(
        phone: Phone,
        store: InMemorySyncStore,
        server: Server,
        kind: RecordKind = weight,
        history: Boolean = true,
        state: StateResponse = StateResponse(),
    ): RunResult = SyncEngine(phone, store, server::send, { now }, ZoneOffset.UTC).run(listOf(kind), state, far, history)

    private fun daysAgo(n: Long) = now.minus(Duration.ofDays(n))

    // ------------------------------------------------------------ history permission later

    /** Without the permission Health Connect starts thirty days back, in the middle of a day. */
    private fun cutOff(kind: RecordKind) = Phone().apply {
        records += rec("new", daysAgo(2), kind)
        records += rec("late that day", daysAgo(30).plus(Duration.ofHours(3)), kind)
        records += rec("early that day", daysAgo(30).minus(Duration.ofHours(3)), kind)
        records += rec("old", daysAgo(400), kind)
        visibleFrom = daysAgo(30)
    }

    @Test
    fun `history allowed after the first import brings what is older, once, and keeps the change token`() = runTest {
        val phone = cutOff(weight)
        val store = InMemorySyncStore()
        val before = Server()
        assertFalse(run(phone, store, before, history = false).backfillPending)
        assertEquals(listOf("new", "late that day"), before.ids())
        assertTrue(store.load("WeightRecord").backfillDone)

        phone.visibleFrom = Instant.EPOCH
        val after = Server()
        assertFalse(run(phone, store, after).backfillPending)
        // The cut-off day is read whole, nothing above it again.
        assertEquals(listOf("late that day", "early that day", "old"), after.ids())
        assertEquals("t1", store.load("WeightRecord").changesToken)

        val third = Server()
        run(phone, store, third)
        assertTrue(third.ids().isEmpty())
    }

    @Test
    fun `the day the permission cut in half gets its whole total`() = runTest {
        val phone = cutOff(steps)
        val store = InMemorySyncStore()
        val before = Server()
        run(phone, store, before, steps, history = false)
        assertEquals(1000.0, before.totals()["2026-10-29"]!!, 0.0)

        phone.visibleFrom = Instant.EPOCH
        val after = Server()
        run(phone, store, after, steps)
        assertEquals(mapOf("2026-10-29" to 2000.0, "2025-10-24" to 1000.0), after.totals())
    }

    @Test
    fun `an import that an earlier app version called done is extended once`() = runTest {
        val phone = cutOff(weight).apply { visibleFrom = Instant.EPOCH }
        val floor = Instant.parse("2026-10-29T00:00:00Z").toEpochMilli()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", TypeState(changesToken = "t9", backfillCursor = floor, backfillFloor = floor, backfillDone = true, backfillSent = 2, counted = true, stored = 2))
        }
        val server = Server()
        run(phone, store, server)
        assertEquals(listOf("late that day", "early that day", "old"), server.ids())
        val st = store.load("WeightRecord")
        assertEquals("t9", st.changesToken)
        assertTrue(st.backfillDone)

        val again = Server()
        run(phone, store, again)
        assertTrue(again.ids().isEmpty())
    }

    @Test
    fun `an old import without the history is completed even when its token expired meanwhile`() = runTest {
        val phone = cutOff(weight).apply { visibleFrom = Instant.EPOCH; expired = true }
        val floor = Instant.parse("2026-10-29T00:00:00Z").toEpochMilli()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", TypeState(changesToken = "t9", lastSyncedAt = daysAgo(1).toEpochMilli(), backfillCursor = floor, backfillFloor = floor, backfillDone = true))
        }
        val server = Server()
        run(phone, store, server)
        assertTrue(server.ids().containsAll(listOf("early that day", "old")))
    }

    @Test
    fun `a type that was empty without the permission is read once it is there`() = runTest {
        val phone = Phone().apply { records += rec("old", daysAgo(400)); visibleFrom = daysAgo(30) }
        val store = InMemorySyncStore()
        run(phone, store, Server(), history = false)
        assertTrue(store.load("WeightRecord").backfillDone)

        phone.visibleFrom = Instant.EPOCH
        val server = Server()
        run(phone, store, server)
        assertEquals(listOf("old"), server.ids())
    }

    // ------------------------------------------------------------ expired token

    private val lastSync = daysAgo(45)

    /** A finished import whose token expired after the last sync. */
    private val finished = TypeState(
        changesToken = "old", lastSyncedAt = lastSync.toEpochMilli(), backfillDone = true,
        backfillFloor = Instant.parse("2025-10-24T00:00:00Z").toEpochMilli(), backfillSent = 3, counted = true, stored = 3,
    )

    private fun gap() = Phone().apply {
        records += rec("new", daysAgo(5))
        records += rec("known", daysAgo(50))
        // Written in the gap for a time long before it.
        records += rec("entered later", daysAgo(200), written = daysAgo(10))
        records += rec("oldest", daysAgo(400))
        expired = true
    }

    @Test
    fun `an expired token sends what was written since the last sync, whenever it was measured`() = runTest {
        val phone = gap()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", finished)
            save(SyncEngine.HISTORY_STATE, TypeState(backfillDone = true))
        }
        val server = Server()
        assertFalse(run(phone, store, server).backfillPending)

        assertEquals(listOf("new", "entered later"), server.ids())
        val st = store.load("WeightRecord")
        assertEquals("t1", st.changesToken)
        assertEquals(now.toEpochMilli(), st.lastSyncedAt)
        assertNull(st.modifiedSince)
        // Like the change log it stands in for, it is not part of the first import's count.
        assertEquals(3L to 3L, st.backfillSent to st.stored)
    }

    @Test
    fun `a read again that breaks off goes on where it was and sends nothing twice`() = runTest {
        val phone = gap()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", finished)
            save(SyncEngine.HISTORY_STATE, TypeState(backfillDone = true))
        }
        val server = Server(failAt = 2)
        runCatching { run(phone, store, server) }
        assertEquals(listOf("new"), server.ids())
        assertFalse(store.load("WeightRecord").backfillDone)

        run(phone, store, server)
        assertEquals(listOf("new", "entered later"), server.ids())
        assertTrue(store.load("WeightRecord").backfillDone)
    }

    @Test
    fun `a token that expires during the first import starts that import over`() = runTest {
        val phone = gap()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", finished.copy(backfillDone = false, backfillCursor = daysAgo(100).toEpochMilli()))
        }
        val server = Server()
        run(phone, store, server)
        assertEquals(listOf("new", "known", "entered later", "oldest"), server.ids())
        assertEquals(4L, store.load("WeightRecord").stored)
    }

    // ------------------------------------------------------------ deletions of summed types

    private val clears = StateResponse(capabilities = listOf(StateResponse.DAY_TOTAL_CLEAR))
    private val summed = RecordKinds.all.filter { it.summed && HealthConnectSource.dailyMetric(it) != null }
    private val live = TypeState(
        changesToken = "t0", lastSyncedAt = now.toEpochMilli(), backfillDone = true,
        backfillFloor = Instant.parse("2026-11-01T00:00:00Z").toEpochMilli(),
    )

    @Test
    fun `a deletion corrects the day total of every summed type for thirty days`() = runTest {
        for (kind in summed) {
            // One of two records of a day three weeks back is gone.
            val phone = Phone().apply { records += rec("left", daysAgo(21), kind); page = ChangesPage(emptyList(), listOf("gone"), "t1", hasMore = false) }
            val store = InMemorySyncStore().apply { save(kind.name, live) }
            val server = Server()
            run(phone, store, server, kind)
            assertEquals(kind.name, 1000.0, server.totals()["2026-11-07"]!!, 0.0)
            assertEquals(kind.name, "t1", store.load(kind.name).changesToken)
        }
    }

    @Test
    fun `a day without data is cleared for every summed type, back to where this phone's history starts`() = runTest {
        for (kind in summed) {
            val phone = Phone().apply { records += rec("left", daysAgo(3), kind); page = ChangesPage(emptyList(), listOf("gone"), "t1", hasMore = false) }
            val store = InMemorySyncStore().apply { save(kind.name, live) }
            val server = Server()
            run(phone, store, server, kind, state = clears)
            val totals = server.totals()
            assertEquals(kind.name, 28, totals.size)
            assertEquals(kind.name, "2026-11-01", totals.keys.min())
            assertEquals(kind.name, 1000.0, totals["2026-11-25"]!!, 0.0)
            assertEquals(kind.name, 0.0, totals["2026-11-07"]!!, 0.0)
            // Every server reads a plain 0 of water as cleared.
            assertEquals(kind.name, if (kind.clearsEmptyDays) 0 else 27, server.cleared().size)
        }
    }

    @Test
    fun `a server that does not take cleared days is sent none`() = runTest {
        val phone = Phone().apply { page = ChangesPage(emptyList(), listOf("gone"), "t1", hasMore = false) }
        val store = InMemorySyncStore().apply { save("StepsRecord", live) }
        val server = Server()
        run(phone, store, server, steps)
        assertTrue(server.batches.isEmpty())
        val plain = WireAggregate.dayTotal(WireAggregate.STEPS, LocalDate.parse("2026-11-07"), 5.0, "x")
        assertFalse("cleared" in WireJson.encodeToString(WireAggregate.serializer(), plain))
    }

    @Test
    fun `without the history permission a day that only looks empty is not cleared`() = runTest {
        val phone = Phone().apply { visibleFrom = daysAgo(30); expired = true }
        val store = InMemorySyncStore().apply {
            save("StepsRecord", live.copy(lastSyncedAt = lastSync.toEpochMilli(), backfillFloor = daysAgo(300).toEpochMilli()))
        }
        val server = Server()
        run(phone, store, server, steps, history = false, state = clears)
        assertEquals("2026-10-30", server.cleared().min())
    }

    @Test
    fun `reading again after an expired token clears thirty days before the gap, but nothing from before this phone`() = runTest {
        // Another phone sent the days before the first of October; one old entry came to this phone later.
        val phone = Phone().apply { records += rec("old", daysAgo(400), steps) }
        val paired = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        for ((floor, first) in listOf(paired to "2026-10-01", 0L to "2026-09-15")) {
            phone.expired = true
            val store = InMemorySyncStore().apply {
                save("StepsRecord", live.copy(lastSyncedAt = lastSync.toEpochMilli(), backfillFloor = floor))
                save(SyncEngine.HISTORY_STATE, TypeState(backfillDone = true))
            }
            val server = Server()
            run(phone, store, server, steps, state = clears)
            assertEquals(first, server.cleared().min())
            assertEquals("2026-11-28", server.cleared().max())
        }
    }

    @Test
    fun `a deletion goes out before the record that takes its place`() = runTest {
        val phone = Phone().apply { page = ChangesPage(listOf(rec("new", daysAgo(1))), listOf("old"), "t1", hasMore = false) }
        val store = InMemorySyncStore().apply { save("WeightRecord", live) }
        val server = Server()
        run(phone, store, server, state = StateResponse(limits = Limits(maxItems = 1)))
        assertEquals(listOf("old"), server.batches[0].deletes)
        assertEquals(listOf("new"), server.batches[1].records.map { it.id })
    }
}
