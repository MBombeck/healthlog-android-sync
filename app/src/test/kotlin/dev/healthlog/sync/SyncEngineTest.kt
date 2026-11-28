package dev.healthlog.sync

import dev.healthlog.sync.api.Limits
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.Batcher
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.SyncEngine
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

class SyncEngineTest {
    private val zone = ZoneOffset.UTC
    private val now = Instant.parse("2026-11-28T12:00:00Z")
    private val far = now.plus(Duration.ofDays(1))
    private val weight = RecordKinds.byName("WeightRecord")!!
    private val steps = RecordKinds.byName("StepsRecord")!!
    private val heartRate = RecordKinds.byName("HeartRateRecord")!!

    private fun rec(id: String, time: Instant, kind: RecordKind = weight, origin: String = "com.example") =
        SourceRecord(WireRecord(type = kind.name, id = id, dataOrigin = origin, time = time.toString()))

    /** Health Connect stand-in: records by type, a scripted change log, tokens as counters. */
    private class FakeSource(var pageSize: Int = 2) : HealthSource {
        val records = mutableMapOf<String, MutableList<SourceRecord>>()
        val changes = mutableMapOf<String, ArrayDeque<ChangesPage>>()
        val calls = mutableListOf<String>()
        var tokens = 0
        var expire = mutableSetOf<String>()

        override suspend fun changesToken(kind: RecordKind): String {
            calls += "token:${kind.name}"
            return "t${++tokens}"
        }

        override suspend fun changes(kind: RecordKind, token: String): ChangesPage {
            calls += "changes:${kind.name}:$token"
            if (token in expire) return ChangesPage(emptyList(), emptyList(), token, hasMore = false, expired = true)
            return changes[kind.name]?.removeFirstOrNull() ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        }

        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage {
            calls += "read:${kind.name}:$start:$end:$pageToken"
            val inWindow = records[kind.name].orEmpty()
                .filter { val t = Instant.parse(it.wire.time); t >= start && t < end }
                .sortedByDescending { it.wire.time }
            val offset = pageToken?.toInt() ?: 0
            val page = inWindow.drop(offset).take(pageSize)
            val next = if (offset + pageSize < inWindow.size) (offset + pageSize).toString() else null
            return RecordsPage(page, next)
        }

        override suspend fun earliest(kind: RecordKind): Instant? =
            records[kind.name]?.minOfOrNull { Instant.parse(it.wire.time) }

        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate): List<WireAggregate> {
            calls += "daily:${kind.name}:$from:$to"
            return generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }
                .map { WireAggregate.dayTotal(WireAggregate.STEPS, it, 1000.0, null) }.toList()
        }

        override suspend fun hourlyHeartRate(start: Instant, end: Instant): List<WireAggregate> {
            calls += "hourly:$start:$end"
            return listOf(WireAggregate.hourlyHeartRate(start.atOffset(ZoneOffset.UTC).toLocalDateTime(), 0, 60.0, 50.0, 70.0))
        }
    }

    private class Server(var failAt: Int? = null) {
        val batches = mutableListOf<Batch>()
        var attempts = 0
        suspend fun send(b: Batch) {
            attempts++
            if (attempts == failAt) throw IllegalStateException("HTTP 503")
            batches += b
        }
        val recordIds get() = batches.flatMap { it.records }.map { it.id }
    }

    private fun engine(source: HealthSource, store: InMemorySyncStore, server: Server, clock: () -> Instant = { now }) =
        SyncEngine(source, store, server::send, clock, zone)

    @Test
    fun `first run takes the change token before reading any history`() = runTest {
        val source = FakeSource().apply { records["WeightRecord"] = mutableListOf(rec("a", now.minus(Duration.ofDays(2)))) }
        val store = InMemorySyncStore()
        engine(source, store, Server()).run(listOf(weight), StateResponse(), far)

        val firstRead = source.calls.indexOfFirst { it.startsWith("read:") }
        assertTrue(source.calls.indexOf("token:WeightRecord") in 0 until firstRead)
        assertEquals("t1", store.load("WeightRecord").changesToken)
    }

    @Test
    fun `backfill walks back in weekly windows to the oldest record and finishes`() = runTest {
        val source = FakeSource()
        source.records["WeightRecord"] = mutableListOf(
            rec("new", now.minus(Duration.ofDays(1))),
            rec("mid", now.minus(Duration.ofDays(10))),
            rec("old", now.minus(Duration.ofDays(40))),
        )
        val store = InMemorySyncStore()
        val server = Server()
        val result = engine(source, store, server).run(listOf(weight), StateResponse(), far)

        assertFalse(result.backfillPending)
        assertEquals(listOf("new", "mid", "old"), server.recordIds)
        val st = store.load("WeightRecord")
        assertTrue(st.backfillDone)
        assertNull(st.backfillPageToken)
        // Windows are at most seven days.
        val window = Regex("""read:\w+:(\S+?Z):(\S+?Z):""")
        source.calls.mapNotNull { window.find(it) }.forEach {
            val (start, end) = it.destructured
            assertTrue(Duration.between(Instant.parse(start), Instant.parse(end)) <= Duration.ofDays(7))
        }
    }

    @Test
    fun `history limit from the server stops the backfill early`() = runTest {
        val source = FakeSource()
        source.records["WeightRecord"] = mutableListOf(rec("recent", now.minus(Duration.ofDays(3))), rec("ancient", now.minus(Duration.ofDays(400))))
        val server = Server()
        engine(source, InMemorySyncStore(), server)
            .run(listOf(weight), StateResponse(historyFrom = now.minus(Duration.ofDays(30)).toString()), far)
        assertEquals(listOf("recent"), server.recordIds)
    }

    @Test
    fun `a failed batch keeps the backfill position and the next run resumes there`() = runTest {
        val source = FakeSource(pageSize = 1)
        source.records["WeightRecord"] = mutableListOf(
            rec("a", now.minus(Duration.ofHours(30))),
            rec("b", now.minus(Duration.ofHours(40))),
            rec("c", now.minus(Duration.ofHours(50))),
        )
        val store = InMemorySyncStore()
        val server = Server(failAt = 2)
        runCatching { engine(source, store, server).run(listOf(weight), StateResponse(), far) }

        assertEquals(listOf("a"), server.recordIds)
        val st = store.load("WeightRecord")
        assertFalse(st.backfillDone)
        assertEquals("1", st.backfillPageToken)

        engine(source, store, server).run(listOf(weight), StateResponse(), far)
        assertEquals(listOf("a", "b", "c"), server.recordIds)
        assertTrue(store.load("WeightRecord").backfillDone)
    }

    @Test
    fun `deadline stops the backfill and reports it pending`() = runTest {
        val source = FakeSource(pageSize = 1)
        source.records["WeightRecord"] = (1..5).map { rec("r$it", now.minus(Duration.ofDays(it * 9L))) }.toMutableList()
        var ticks = 0L
        val clock = { now.plusSeconds(ticks++) }
        val store = InMemorySyncStore()
        val result = engine(source, store, Server(), clock).run(listOf(weight), StateResponse(), deadline = now.plusSeconds(6))

        assertTrue(result.backfillPending)
        assertFalse(store.load("WeightRecord").backfillDone)
    }

    @Test
    fun `change token moves only after the server took the batch`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        engine(source, store, Server()).run(listOf(weight), StateResponse(), far) // token t1, empty history
        source.changes["WeightRecord"] = ArrayDeque(
            listOf(ChangesPage(listOf(rec("x", now)), listOf("gone"), nextToken = "t-next", hasMore = false)),
        )

        val failing = Server(failAt = 1)
        runCatching { engine(source, store, failing).run(listOf(weight), StateResponse(), far) }
        assertEquals("t1", store.load("WeightRecord").changesToken)

        source.changes["WeightRecord"] = ArrayDeque(
            listOf(ChangesPage(listOf(rec("x", now)), listOf("gone"), nextToken = "t-next", hasMore = false)),
        )
        val ok = Server()
        engine(source, store, ok).run(listOf(weight), StateResponse(), far)
        assertEquals("t-next", store.load("WeightRecord").changesToken)
        assertEquals(listOf("x"), ok.recordIds)
        assertEquals(listOf("gone"), ok.batches.single().deletes)
    }

    @Test
    fun `expired token re-reads since the last sync and takes a fresh token`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        val lastSync = now.minus(Duration.ofDays(45))
        store.save("WeightRecord", dev.healthlog.sync.sync.TypeState(changesToken = "old", lastSyncedAt = lastSync.toEpochMilli(), backfillDone = true))
        source.expire += "old"
        source.records["WeightRecord"] = mutableListOf(
            rec("before", lastSync.minus(Duration.ofDays(2))),
            rec("after", now.minus(Duration.ofDays(5))),
        )
        val server = Server()
        engine(source, store, server).run(listOf(weight), StateResponse(), far)

        assertEquals(listOf("after"), server.recordIds)
        val st = store.load("WeightRecord")
        assertEquals("t1", st.changesToken)
        assertEquals(now.toEpochMilli(), st.lastSyncedAt)
    }

    @Test
    fun `skip packages are not sent`() = runTest {
        val source = FakeSource()
        source.records["WeightRecord"] = mutableListOf(
            rec("own", now.minus(Duration.ofDays(1))),
            rec("withings", now.minus(Duration.ofDays(1)), origin = "com.withings.wiscale2"),
        )
        val server = Server()
        engine(source, InMemorySyncStore(), server)
            .run(listOf(weight), StateResponse(skipPackages = listOf("com.withings.wiscale2")), far)
        assertEquals(listOf("own"), server.recordIds)
    }

    @Test
    fun `summed types send day totals for the days a change touched`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        store.save("StepsRecord", dev.healthlog.sync.sync.TypeState(changesToken = "s1", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        val changed = SourceRecord(
            WireRecord(
                type = "StepsRecord", id = "st", dataOrigin = "com.example",
                startTime = "2026-11-26T23:30:00Z", endTime = "2026-11-27T00:30:00Z",
            ),
        )
        source.changes["StepsRecord"] = ArrayDeque(listOf(ChangesPage(listOf(changed), emptyList(), "s2", hasMore = false)))
        val server = Server()
        engine(source, store, server).run(listOf(steps), StateResponse(), far)

        assertTrue(server.recordIds.isEmpty())
        assertEquals(listOf("2026-11-26", "2026-11-27"), server.batches.flatMap { it.aggregates }.map { it.day })
        assertEquals("s2", store.load("StepsRecord").changesToken)
    }

    @Test
    fun `heart rate older than the raw window goes out as hourly means`() = runTest {
        val source = FakeSource()
        source.records["HeartRateRecord"] = mutableListOf(
            rec("recent", now.minus(Duration.ofDays(2)), kind = heartRate),
            rec("old", now.minus(Duration.ofDays(100)), kind = heartRate),
        )
        val server = Server()
        engine(source, InMemorySyncStore(), server)
            .run(listOf(heartRate), StateResponse(rawHeartRateFrom = now.minus(Duration.ofDays(90)).toString()), far)

        assertEquals(listOf("recent"), server.recordIds)
        val rawFrom = now.minus(Duration.ofDays(90))
        source.calls.filter { it.startsWith("hourly:") }.forEach {
            val end = Instant.parse(it.removePrefix("hourly:").substringAfter("Z:"))
            assertTrue(end <= rawFrom)
        }
        val hourly = server.batches.flatMap { it.aggregates }
        assertTrue(hourly.isNotEmpty())
        assertTrue(hourly.all { it.metric == WireAggregate.HEART_RATE && it.hour!!.matches(Regex("""\d{4}-\d{2}-\d{2}T\d{2}""")) })
    }

    @Test
    fun `change log batches go out as live, history as backfill`() = runTest {
        val source = FakeSource()
        source.records["WeightRecord"] = mutableListOf(rec("old", now.minus(Duration.ofDays(3))))
        source.changes["WeightRecord"] = ArrayDeque(
            listOf(ChangesPage(listOf(rec("new", now)), emptyList(), "t2", hasMore = false)),
        )
        val server = Server()
        engine(source, InMemorySyncStore(), server).run(listOf(weight), StateResponse(), far)

        val phaseOf = server.batches.flatMap { b -> b.records.map { it.id to b.phase } }.toMap()
        assertEquals(dev.healthlog.sync.api.Phase.LIVE, phaseOf["new"])
        assertEquals(dev.healthlog.sync.api.Phase.BACKFILL, phaseOf["old"])
    }

    @Test
    fun `batcher splits at the item and sample limits`() = runTest {
        val sent = mutableListOf<Batch>()
        val batcher = Batcher(Limits(maxItems = 3, maxSamples = 10, maxBytes = 4_000_000)) { sent += it }
        repeat(7) { batcher.delete("id$it") }
        batcher.flush()
        assertEquals(listOf(3, 3, 1), sent.map { it.deletes.size })

        sent.clear()
        repeat(3) { batcher.add(rec("hr$it", now, heartRate).copy(samples = 6)) }
        batcher.flush()
        assertEquals(listOf(1, 1, 1), sent.map { it.records.size })
    }

    @Test
    fun `contiguous runs group consecutive days`() {
        val d = LocalDate.parse("2026-11-01")
        val runs = SyncEngine.contiguousRuns(setOf(d, d.plusDays(1), d.plusDays(5), d.plusDays(2)))
        assertEquals(listOf(listOf(d, d.plusDays(1), d.plusDays(2)), listOf(d.plusDays(5))), runs)
    }

    @Test
    fun `one record the server refuses is dropped and the change token still moves`() = runTest {
        val source = FakeSource()
        source.changes["WeightRecord"] = ArrayDeque(
            listOf(ChangesPage(listOf(rec("good", now), rec("bad", now)), emptyList(), "t2", hasMore = false)),
        )
        val store = InMemorySyncStore()
        val accepted = mutableListOf<String>()
        val send: suspend (Batch) -> Unit = { b ->
            if (b.records.any { it.id == "bad" }) throw dev.healthlog.sync.api.ApiException.Failed(422, "invalid")
            accepted += b.records.map { it.id }
        }
        val result = SyncEngine(source, store, send, { now }, zone).run(listOf(weight), StateResponse(), far)

        assertEquals(listOf("good"), accepted)
        assertEquals(1, result.dropped)
        assertEquals("t2", store.load("WeightRecord").changesToken)
    }

    @Test
    fun `a refused batch the brake cannot isolate keeps the old token`() = runTest {
        val source = FakeSource()
        source.changes["WeightRecord"] = ArrayDeque(
            listOf(ChangesPage(listOf(rec("bad", now)), emptyList(), "t2", hasMore = false)),
        )
        val store = InMemorySyncStore()
        val send: suspend (Batch) -> Unit = { throw dev.healthlog.sync.api.ApiException.Failed(422, "invalid") }
        try {
            SyncEngine(source, store, send, { now }, zone).run(listOf(weight), StateResponse(), far)
        } catch (e: dev.healthlog.sync.api.ApiException.Failed) {
            // Nothing was accepted in this run, so nothing may be dropped.
        }
        assertEquals("t1", store.load("WeightRecord").changesToken)
    }
}
