package dev.healthlog.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.Limits
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireDevice
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireSample
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.Batcher
import dev.healthlog.sync.sync.ImportProgress
import dev.healthlog.sync.sync.InMemorySyncStore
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

        /** What goes wrong with a call, by its line in [calls]. */
        var fail: (String) -> Exception? = { null }

        private fun note(call: String) {
            calls += call
            fail(call)?.let { throw it }
        }

        /** Health Connect without the history permission: a read that starts before this is refused. */
        var readFloor: Instant? = null

        override suspend fun changesToken(kind: RecordKind): String {
            note("token:${kind.name}")
            return "t${++tokens}"
        }

        override suspend fun changes(kind: RecordKind, token: String): ChangesPage {
            note("changes:${kind.name}:$token")
            if (token in expire) return ChangesPage(emptyList(), emptyList(), token, hasMore = false, expired = true)
            return changes[kind.name]?.removeFirstOrNull() ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        }

        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage {
            note("read:${kind.name}:$start:$end:$pageToken")
            readFloor?.let { if (start < it) throw SecurityException("history not granted") }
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
            note("daily:${kind.name}:$from:$to")
            readFloor?.let { if (from.atStartOfDay().toInstant(ZoneOffset.UTC) < it) throw SecurityException("history not granted") }
            return generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }
                .map { WireAggregate.dayTotal(WireAggregate.STEPS, it, 1000.0, null) }.toList()
        }

        override suspend fun hourlyHeartRate(start: Instant, end: Instant): List<WireAggregate> {
            note("hourly:$start:$end")
            return listOf(WireAggregate.hourlyHeartRate(start.atOffset(ZoneOffset.UTC).toLocalDateTime(), 0, 60.0, 50.0, 70.0))
        }
    }

    private class Server(var failAt: Int? = null) {
        val batches = mutableListOf<Batch>()
        var attempts = 0
        suspend fun send(b: Batch): BatchResponse? {
            attempts++
            if (attempts == failAt) throw IllegalStateException("HTTP 503")
            batches += b
            return null
        }
        val recordIds get() = batches.flatMap { it.records }.map { it.id }
    }

    private fun engine(
        source: HealthSource,
        store: InMemorySyncStore,
        server: Server,
        clock: () -> Instant = { now },
        onPass: suspend (Int, Int) -> Unit = { _, _ -> },
    ) = SyncEngine(source, store, server::send, clock, zone, onPass)

    /** A heart-rate series of [count] samples, one a second from [start]. */
    private fun series(id: String, start: Instant, count: Int): SourceRecord {
        val samples = (0 until count).map { WireSample(start.plusSeconds(it.toLong()).toString(), 60.0 + it % 40) }
        return SourceRecord(
            WireRecord(
                type = "HeartRateRecord", id = id, dataOrigin = "com.example", deviceType = 1,
                time = start.toString(), startTime = start.toString(), endTime = start.plusSeconds(count.toLong()).toString(),
                samples = samples,
            ),
            samples = count,
        )
    }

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
    fun `backfill walks back to the oldest record in windows that grow while little is in them`() = runTest {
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
        // A week first, then twice as far each time, down to the oldest day.
        assertEquals(listOf(7L, 14L, 20L), windows(source))
    }

    /** The days each read of the history spanned, in order. */
    private fun windows(source: FakeSource): List<Long> {
        val window = Regex("""read:\w+:(\S+?Z):(\S+?Z):""")
        return source.calls.mapNotNull { window.find(it) }.map {
            val (start, end) = it.destructured
            Duration.between(Instant.parse(start), Instant.parse(end)).toDays()
        }
    }

    @Test
    fun `ten years with next to nothing in them cost a few reads, not one a week`() = runTest {
        val source = FakeSource()
        source.records["WeightRecord"] = mutableListOf(rec("today", now), rec("ten years ago", now.minus(Duration.ofDays(3650))))
        val server = Server()
        engine(source, InMemorySyncStore(), server).run(listOf(weight), StateResponse(), far)
        assertEquals(listOf("today", "ten years ago"), server.recordIds)
        assertTrue(windows(source).toString(), windows(source).size <= 20 && windows(source).max() <= 364)
    }

    @Test
    fun `a full stretch behind a long gap is read whole, page by page and in turns with the other types`() = runTest {
        val source = FakeSource(pageSize = 2)
        source.records["WeightRecord"] = mutableListOf(rec("w0", now))
        source.records["WeightRecord"]!! += (1..7).map { rec("w$it", now.minus(Duration.ofDays(300)).minus(Duration.ofHours(it.toLong()))) }
        source.records["HeartRateRecord"] = (0..5).map { rec("h$it", now.minus(Duration.ofDays(60L * it)), kind = heartRate) }.toMutableList()
        val server = Server()
        val store = InMemorySyncStore()
        engine(source, store, server).run(listOf(weight, heartRate), StateResponse(rawHeartRateDays = 1000), far)

        assertEquals((0..7).map { "w$it" }, server.recordIds.filter { it.startsWith("w") })
        assertEquals((0..5).map { "h$it" }, server.recordIds.filter { it.startsWith("h") })
        // The last page of the one is not waited for by the other.
        assertTrue(server.recordIds.indexOf("h5") < server.recordIds.indexOf("w7"))
        assertTrue(store.load("WeightRecord").backfillDone)
        assertEquals(8L, store.load("WeightRecord").backfillSent)
    }

    @Test
    fun `hourly means never ask for more hours than Health Connect sums up at once`() = runTest {
        val source = FakeSource()
        source.records["HeartRateRecord"] = mutableListOf(rec("first", now.minus(Duration.ofDays(3000)), kind = heartRate))
        engine(source, InMemorySyncStore(), Server()).run(listOf(heartRate), StateResponse(), far)
        val hours = source.calls.filter { it.startsWith("hourly:") }.map {
            val (start, end) = Regex("""hourly:(\S+?Z):(\S+?Z)""").find(it)!!.destructured
            Duration.between(Instant.parse(start), Instant.parse(end)).toHours()
        }
        assertTrue(hours.toString(), hours.max() in 1000..5000)
    }

    @Test
    fun `backfill counts what it sent per type, also across a run that resumes`() = runTest {
        val source = FakeSource(pageSize = 1)
        source.records["WeightRecord"] = mutableListOf(
            rec("a", now.minus(Duration.ofHours(30))),
            rec("b", now.minus(Duration.ofDays(10))),
            rec("c", now.minus(Duration.ofDays(20))),
        )
        val store = InMemorySyncStore()
        val server = Server(failAt = 2)
        runCatching { engine(source, store, server).run(listOf(weight), StateResponse(), far) }
        assertEquals(1L, store.load("WeightRecord").backfillSent)

        engine(source, store, server).run(listOf(weight), StateResponse(), far)
        assertEquals(3L, store.load("WeightRecord").backfillSent)
        assertEquals(server.recordIds.size.toLong(), store.load("WeightRecord").backfillSent)
    }

    @Test
    fun `day totals count toward the backfill of a summed type`() = runTest {
        val source = FakeSource().apply { records["StepsRecord"] = mutableListOf(rec("s", now.minus(Duration.ofDays(2)), kind = steps)) }
        val store = InMemorySyncStore()
        val server = Server()
        engine(source, store, server).run(listOf(steps), StateResponse(), far)
        val totals = server.batches.flatMap { it.aggregates }.size.toLong()
        assertTrue(totals > 0)
        assertEquals(totals, store.load("StepsRecord").backfillSent)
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
        // One record a batch, so the window's pages go out one by one.
        val state = StateResponse(limits = Limits(maxItems = 1))
        runCatching { engine(source, store, server).run(listOf(weight), state, far) }

        assertEquals(listOf("a"), server.recordIds)
        val st = store.load("WeightRecord")
        assertFalse(st.backfillDone)
        assertEquals("1", st.backfillPageToken)

        engine(source, store, server).run(listOf(weight), state, far)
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
    fun `a record deleted and written again is not deleted on a server that would lose it`() = runTest {
        suspend fun sent(state: StateResponse): Server {
            val source = FakeSource()
            val store = InMemorySyncStore()
            engine(source, store, Server()).run(listOf(weight), state, far)
            source.changes["WeightRecord"] = ArrayDeque(
                listOf(ChangesPage(listOf(rec("x", now)), listOf("x", "gone"), nextToken = "t-next", hasMore = false)),
            )
            return Server().also { engine(source, store, it).run(listOf(weight), state, far) }
        }

        val before = sent(StateResponse())
        assertEquals(listOf("x"), before.recordIds)
        assertEquals(listOf("gone"), before.batches.flatMap { it.deletes })

        // From 1.51 on the server takes the old version out and keeps the new one.
        val since = sent(StateResponse(capabilities = listOf(StateResponse.DAY_TOTAL_REPLACES)))
        assertEquals(listOf("x"), since.recordIds)
        assertEquals(listOf("x", "gone"), since.batches.flatMap { it.deletes })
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
        val send: suspend (Batch) -> BatchResponse? = { b ->
            if (b.records.any { it.id == "bad" }) throw dev.healthlog.sync.api.ApiException.Failed(422, "invalid")
            accepted += b.records.map { it.id }
            null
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
        val send: suspend (Batch) -> BatchResponse? = { throw dev.healthlog.sync.api.ApiException.Failed(422, "invalid") }
        try {
            SyncEngine(source, store, send, { now }, zone).run(listOf(weight), StateResponse(), far)
        } catch (e: dev.healthlog.sync.api.ApiException.Failed) {
            // Nothing was accepted in this run, so nothing may be dropped.
        }
        assertEquals("t1", store.load("WeightRecord").changesToken)
    }
    // ------------------------------------------------------------ long heart-rate series

    @Test
    fun `a heart-rate series larger than a batch goes out in parts under the same id`() = runTest {
        val sent = mutableListOf<Batch>()
        val limits = Limits()
        val batcher = Batcher(limits) { sent += it }
        val record = series("workout", now.minus(Duration.ofHours(5)), 12_000)
        batcher.add(record)
        batcher.flush()

        val parts = sent.flatMap { it.records }
        assertEquals(listOf(5_000, 5_000, 2_000), parts.map { it.samples!!.size })
        assertTrue(sent.all { b -> b.records.sumOf { it.samples!!.size } <= limits.maxSamples })
        // Same record apart from the samples, so the server joins the parts.
        assertEquals(setOf(record.wire.copy(samples = null)), parts.map { it.copy(samples = null) }.toSet())
        // Every sample exactly once, in order.
        assertEquals(record.wire.samples, parts.flatMap { it.samples!! })
    }

    @Test
    fun `a long series from the change log reaches the server whole and nothing is dropped`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        store.save("HeartRateRecord", TypeState(changesToken = "h1", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        val record = series("workout", now.minus(Duration.ofHours(5)), 12_000)
        source.changes["HeartRateRecord"] = ArrayDeque(listOf(ChangesPage(listOf(record), emptyList(), "h2", hasMore = false)))
        // The server's own rule: more than maxSamples in one batch is refused as too large.
        val accepted = mutableListOf<Batch>()
        val send: suspend (Batch) -> BatchResponse? = { b ->
            if (b.records.sumOf { it.samples?.size ?: 0 } > 5_000) throw dev.healthlog.sync.api.ApiException.Failed(422, "too_large")
            accepted += b
            null
        }
        val result = SyncEngine(source, store, send, { now }, zone).run(listOf(heartRate), StateResponse(), far)

        assertEquals(0, result.dropped)
        assertEquals(record.wire.samples, accepted.flatMap { it.records }.flatMap { it.samples!! })
        assertTrue(accepted.flatMap { it.records }.all { it.id == "workout" })
        assertEquals("h2", store.load("HeartRateRecord").changesToken)
    }

    @Test
    fun `a day of five-minute heart-rate records fits the sample limit batch by batch`() = runTest {
        val sent = mutableListOf<Batch>()
        val limits = Limits()
        val batcher = Batcher(limits) { sent += it }
        val midnight = Instant.parse("2026-11-27T00:00:00Z")
        val day = (0 until 288).map { series("r$it", midnight.plus(Duration.ofMinutes(5L * it)), 60) }
        day.forEach { batcher.add(it) }
        batcher.flush()

        assertTrue(sent.size > 1)
        assertTrue(sent.all { b -> b.records.sumOf { it.samples!!.size } <= limits.maxSamples && b.records.size <= limits.maxItems })
        assertEquals(day.map { it.wire.id }, sent.flatMap { it.records }.map { it.id })
        assertEquals(288 * 60, sent.flatMap { it.records }.sumOf { it.samples!!.size })
        assertEquals(day.flatMap { it.wire.samples!! }, sent.flatMap { it.records }.flatMap { it.samples!! })
    }

    // ------------------------------------------------------------ first-import order

    private fun twoTypesWithHistory() = FakeSource().apply {
        records["WeightRecord"] = mutableListOf(rec("w-new", now.minus(Duration.ofDays(1))), rec("w-old", now.minus(Duration.ofDays(20))))
        records["HeartRateRecord"] = mutableListOf(
            rec("h-new", now.minus(Duration.ofDays(2)), kind = heartRate),
            rec("h-old", now.minus(Duration.ofDays(15)), kind = heartRate),
        )
        // Steps since three weeks ago; the fake has a total for every day asked.
        records["StepsRecord"] = mutableListOf(rec("s", now.minus(Duration.ofDays(20)), kind = steps))
    }

    @Test
    fun `the first pass sends the newest week of every type before any type goes further back`() = runTest {
        val source = twoTypesWithHistory()
        val server = Server()
        val afterPass = mutableListOf<Pair<List<String>, List<String>>>()
        val progress = mutableListOf<Pair<Int, Int>>()
        val kinds = listOf(weight, heartRate, steps)
        val result = engine(source, InMemorySyncStore(), server, onPass = { done, total ->
            afterPass += server.recordIds.toList() to server.batches.flatMap { it.aggregates }.mapNotNull { it.day }
            progress += done to total
        }).run(kinds, StateResponse(), far)

        val (records, days) = afterPass.first()
        assertEquals(listOf("w-new", "h-new"), records)
        // The same week of steps, up to today.
        assertEquals("2026-11-22", days.min())
        assertEquals("2026-11-28", days.max())
        assertFalse(result.backfillPending)
        assertEquals(listOf("w-new", "h-new", "w-old", "h-old"), server.recordIds)
        // Progress moves while the run goes and ends with every type done.
        assertEquals(0 to 3, progress.first())
        assertEquals(3 to 3, progress.last())
        assertEquals(progress.map { it.first }.sorted(), progress.map { it.first })
    }

    @Test
    fun `the types of one pass share a batch`() = runTest {
        val server = Server()
        var passes = 0
        engine(twoTypesWithHistory(), InMemorySyncStore(), server, onPass = { _, _ -> passes++ })
            .run(listOf(weight, heartRate, steps), StateResponse(), far)

        // One request a pass, not one a type and week.
        assertEquals(passes, server.batches.size)
        assertEquals(listOf("w-new", "h-new"), server.batches.first().records.map { it.id })
        assertTrue(server.batches.first().aggregates.isNotEmpty())
    }

    @Test
    fun `a failed batch of several types moves none of them`() = runTest {
        val source = twoTypesWithHistory()
        val store = InMemorySyncStore()
        val kinds = listOf(weight, heartRate, steps)
        val before = kinds.associateWith { store.load(it.name) }
        // The first backfill batch carries the newest week of all three types.
        val server = Server(failAt = 1)
        runCatching { engine(source, store, server).run(kinds, StateResponse(), far) }

        assertTrue(server.batches.isEmpty())
        kinds.forEach {
            val st = store.load(it.name)
            // The change token was taken before the backfill; the history is untouched.
            assertEquals(it.name, before.getValue(it).backfillSent, st.backfillSent)
            assertFalse(it.name, st.backfillDone)
            assertEquals(it.name, Instant.parse("2026-11-29T00:00:00Z").toEpochMilli(), st.backfillCursor)
        }

        engine(source, store, server).run(kinds, StateResponse(), far)
        assertEquals(listOf("w-new", "h-new", "w-old", "h-old"), server.recordIds)
        val days = server.batches.flatMap { it.aggregates }.mapNotNull { it.day }
        assertEquals(days.size, days.toSet().size)
        kinds.forEach { assertTrue(store.load(it.name).backfillDone) }
    }

    @Test
    fun `a run that stops after a pass resumes where it was and sends nothing twice`() = runTest {
        val source = twoTypesWithHistory()
        val store = InMemorySyncStore()
        val server = Server()
        val kinds = listOf(weight, heartRate, steps)
        var time = now
        val first = engine(source, store, server, clock = { time }, onPass = { _, _ -> time = far.plusSeconds(1) })
            .run(kinds, StateResponse(), far)

        assertTrue(first.backfillPending)
        assertEquals(listOf("w-new", "h-new"), server.recordIds)
        val cursor = Instant.parse("2026-11-22T00:00:00Z").toEpochMilli()
        kinds.forEach {
            val st = store.load(it.name)
            assertFalse(st.backfillDone)
            assertEquals(cursor, st.backfillCursor)
        }

        val readsBefore = source.calls.size
        val second = engine(source, store, server).run(kinds, StateResponse(), far)

        assertFalse(second.backfillPending)
        assertEquals(listOf("w-new", "h-new", "w-old", "h-old"), server.recordIds)
        val days = server.batches.flatMap { it.aggregates }.mapNotNull { it.day }
        assertEquals(days.size, days.toSet().size)
        // The second run never reads the week the first one finished.
        val reread = source.calls.drop(readsBefore).filter { it.startsWith("read:") && it.contains(":2026-11-29T00:00:00Z:") }
        assertTrue(reread.toString(), reread.isEmpty())
        kinds.forEach { assertTrue(store.load(it.name).backfillDone) }
    }

    // ------------------------------------------------------------ origin

    private fun withDevice(id: String) = SourceRecord(
        WireRecord(
            type = "WeightRecord", id = id, dataOrigin = "com.example", deviceType = 2,
            device = WireDevice("Withings", "Body+"), time = now.minus(Duration.ofDays(1)).toString(),
        ),
    )

    @Test
    fun `maker and model go out only to a server that announces record-origin`() = runTest {
        val old = Server()
        engine(FakeSource().apply { records["WeightRecord"] = mutableListOf(withDevice("a")) }, InMemorySyncStore(), old)
            .run(listOf(weight), StateResponse(), far)
        val plain = old.batches.flatMap { it.records }.single()
        assertNull(plain.device)
        // Package and device class were always part of the contract.
        assertEquals("com.example", plain.dataOrigin)
        assertEquals(2, plain.deviceType)

        val new = Server()
        engine(FakeSource().apply { records["WeightRecord"] = mutableListOf(withDevice("a")) }, InMemorySyncStore(), new)
            .run(listOf(weight), StateResponse(capabilities = listOf("record-origin")), far)
        assertEquals(WireDevice("Withings", "Body+"), new.batches.flatMap { it.records }.single().device)
    }

    private fun withDetail(id: String) = SourceRecord(
        WireRecord(
            type = "WeightRecord", id = id, recordingMethod = 3,
            time = now.minus(Duration.ofDays(1)).toString(),
        ),
    )

    @Test
    fun `how a record came about goes out only to a server that announces record-detail`() = runTest {
        val old = Server()
        engine(FakeSource().apply { records["WeightRecord"] = mutableListOf(withDetail("a")) }, InMemorySyncStore(), old)
            .run(listOf(weight), StateResponse(capabilities = listOf("record-origin")), far)
        assertNull(old.batches.flatMap { it.records }.single().recordingMethod)

        val new = Server()
        engine(FakeSource().apply { records["WeightRecord"] = mutableListOf(withDetail("a")) }, InMemorySyncStore(), new)
            .run(listOf(weight), StateResponse(capabilities = listOf("record-origin", "record-detail")), far)
        assertEquals(3, new.batches.flatMap { it.records }.single().recordingMethod)
    }

    // ------------------------------------------------------------ one request for all types, and one type that fails

    private fun change(id: String, kind: RecordKind, token: String, hasMore: Boolean = false) =
        ChangesPage(listOf(rec(id, now, kind)), emptyList(), token, hasMore)

    @Test
    fun `what is new in several types goes out in one request, and its failure moves no token`() = runTest {
        val kinds = listOf("WeightRecord", "BodyFatRecord", "RestingHeartRateRecord", "BloodGlucoseRecord", "HeightRecord").map { RecordKinds.byName(it)!! }
        val store = InMemorySyncStore()
        kinds.forEach { store.save(it.name, TypeState(changesToken = "old", lastSyncedAt = now.toEpochMilli(), backfillDone = true)) }
        val source = FakeSource()
        fun news() = kinds.forEach { source.changes[it.name] = ArrayDeque(listOf(change(it.name, it, "new"))) }

        news()
        val down = Server(failAt = 1)
        assertTrue(runCatching { engine(source, store, down).run(kinds, StateResponse(), far) }.isFailure)
        kinds.forEach { assertEquals(it.name, "old", store.load(it.name).changesToken) }

        news()
        val server = Server()
        engine(source, store, server).run(kinds, StateResponse(), far)
        assertEquals(kinds.map { it.name }, server.batches.single().records.map { it.type })
        kinds.forEach { assertEquals(it.name, "new", store.load(it.name).changesToken) }
    }

    @Test
    fun `a long change log counts each day of a summed type once`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        store.save("StepsRecord", TypeState(changesToken = "s0", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        source.changes["StepsRecord"] = ArrayDeque((1..4).map { change("s$it", steps, "s$it", hasMore = it < 4) })
        val server = Server()
        engine(source, store, server).run(listOf(steps), StateResponse(), far)
        assertEquals(listOf("2026-11-28"), server.batches.flatMap { it.aggregates }.map { it.day })
        assertEquals(1, source.calls.count { it.startsWith("daily:") })
        assertEquals("s4", store.load("StepsRecord").changesToken)
        assertTrue(store.load("StepsRecord").daysToCount.isEmpty())
    }

    @Test
    fun `a long change log of a summed type goes on where Health Connect stopped answering, and no day is lost`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        store.save("StepsRecord", TypeState(changesToken = "s0", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        fun page(i: Int) = ChangesPage(listOf(rec("s$i", now.minus(Duration.ofDays(2L * i)), steps)), emptyList(), "s$i", hasMore = i < 4)
        source.changes["StepsRecord"] = ArrayDeque((1..4).map(::page))
        source.fail = { if (it == "changes:StepsRecord:s2") IllegalStateException("API call quota exceeded") else null }
        val server = Server()
        assertTrue(runCatching { engine(source, store, server).run(listOf(steps), StateResponse(), far) }.isFailure)
        assertEquals("s2", store.load("StepsRecord").changesToken)
        assertTrue(server.batches.isEmpty())

        // Spent again when the days are counted: still nothing is read twice but the last page.
        source.fail = { if (it.startsWith("daily:")) IllegalStateException("API call quota exceeded") else null }
        assertTrue(runCatching { engine(source, store, server).run(listOf(steps), StateResponse(), far) }.isFailure)
        assertEquals("s3", store.load("StepsRecord").changesToken)

        source.fail = { null }
        source.changes["StepsRecord"] = ArrayDeque(listOf(page(4)))
        engine(source, store, server).run(listOf(steps), StateResponse(), far)
        assertEquals(listOf("2026-11-20", "2026-11-22", "2026-11-24", "2026-11-26"), server.batches.flatMap { it.aggregates }.map { it.day })
        assertEquals("s4", store.load("StepsRecord").changesToken)
        assertTrue(store.load("StepsRecord").daysToCount.isEmpty())
    }

    @Test
    fun `a type Health Connect cannot read holds none of the others up`() = runTest {
        for (broken in listOf("changes:WeightRecord", "read:WeightRecord")) {
            val source = twoTypesWithHistory()
            // What the client throws over a record that breaks its own rules.
            source.fail = { if (it.startsWith(broken)) IllegalArgumentException("weight must not be negative") else null }
            source.changes["HeartRateRecord"] = ArrayDeque(listOf(change("h-live", heartRate, "h1")))
            val store = InMemorySyncStore()
            val server = Server()
            val result = engine(source, store, server).run(listOf(weight, heartRate, steps), StateResponse(), far)

            assertEquals(broken, setOf("WeightRecord"), result.unreadable)
            assertEquals(broken, listOf("h-live", "h-new", "h-old"), server.recordIds)
            assertTrue(broken, store.load("HeartRateRecord").backfillDone && store.load("StepsRecord").backfillDone)
            // Not done, so the next run tries again, but not at once: that would never end.
            assertFalse(broken, store.load("WeightRecord").backfillDone)
            assertFalse(broken, result.pending)

            source.fail = { null }
            assertTrue(engine(source, store, server).run(listOf(weight, heartRate, steps), StateResponse(), far).unreadable.isEmpty())
            assertEquals(broken, listOf("w-new", "w-old"), server.recordIds.filter { it.startsWith("w") })
        }
    }

    @Test
    fun `when Health Connect stops answering, what was read before still goes out and counts`() = runTest {
        val spent = IllegalStateException("API call quota exceeded")
        val source = twoTypesWithHistory()
        source.changes["WeightRecord"] = ArrayDeque(listOf(change("w-live", weight, "w1")))
        source.fail = { if (it.startsWith("changes:HeartRateRecord")) spent else null }
        val store = InMemorySyncStore()
        val server = Server()
        assertEquals(spent, runCatching { engine(source, store, server).run(listOf(weight, heartRate), StateResponse(), far) }.exceptionOrNull())
        assertEquals(listOf("w-live"), server.recordIds)
        assertEquals("w1", store.load("WeightRecord").changesToken)

        // In the history the same: the week before the stop is not read again.
        source.fail = { if (it.startsWith("read:HeartRateRecord")) spent else null }
        runCatching { engine(source, store, server).run(listOf(weight, heartRate), StateResponse(), far) }
        assertEquals(listOf("w-live", "w-new"), server.recordIds)
        assertEquals(1L, store.load("WeightRecord").backfillSent)
    }

    // ------------------------------------------------------------ change log edge cases

    @Test
    fun `an expired token without the history permission re-reads no further back than Health Connect allows`() = runTest {
        for (kind in listOf(weight, steps)) {
            val source = FakeSource()
            val store = InMemorySyncStore()
            store.save(kind.name, TypeState(changesToken = "old", lastSyncedAt = now.minus(Duration.ofDays(45)).toEpochMilli(), backfillDone = true))
            source.expire += "old"
            source.readFloor = now.minus(Duration.ofDays(30))
            source.records[kind.name] = mutableListOf(
                rec("lost", now.minus(Duration.ofDays(40)), kind),
                rec("recent", now.minus(Duration.ofDays(5)), kind),
            )
            val server = Server()
            engine(source, store, server).run(listOf(kind), StateResponse(), far, history = false)

            // The read went through, so the fresh token is stored and the type moves on.
            assertEquals("t1", store.load(kind.name).changesToken)
            assertEquals(now.toEpochMilli(), store.load(kind.name).lastSyncedAt)
            if (kind == weight) {
                assertEquals(listOf("recent"), server.recordIds)
                assertTrue(source.calls.any { it.startsWith("read:WeightRecord:${now.minus(Duration.ofDays(30))}:") })
            } else {
                // Day totals start with the first whole day inside the 30 days.
                assertEquals("2026-10-30", server.batches.flatMap { it.aggregates }.mapNotNull { it.day }.min())
            }
        }
    }

    @Test
    fun `a long change log stops at the deadline, keeps its token and is finished by the next run`() = runTest {
        val source = FakeSource()
        val store = InMemorySyncStore()
        store.save("WeightRecord", TypeState(changesToken = "c0", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        store.save("StepsRecord", TypeState(changesToken = "s0", lastSyncedAt = now.toEpochMilli(), backfillDone = true))
        source.changes["WeightRecord"] = ArrayDeque(
            listOf(
                ChangesPage(listOf(rec("one", now)), emptyList(), "c1", hasMore = true),
                ChangesPage(listOf(rec("two", now)), emptyList(), "c2", hasMore = true),
                ChangesPage(listOf(rec("three", now)), emptyList(), "c3", hasMore = false),
            ),
        )
        val server = Server()
        var time = now
        // Time is up once the first page is on the server.
        val send: suspend (Batch) -> BatchResponse? = { server.send(it).also { time = far.plusSeconds(1) } }
        val first = SyncEngine(source, store, send, { time }, zone).run(listOf(weight, steps), StateResponse(), far)

        assertTrue(first.changesPending)
        assertTrue(first.pending)
        assertEquals(listOf("one"), server.recordIds)
        assertEquals("c1", store.load("WeightRecord").changesToken)
        // The type behind was not touched.
        assertFalse(source.calls.any { it.startsWith("changes:StepsRecord") })

        val second = engine(source, store, server).run(listOf(weight, steps), StateResponse(), far)
        assertFalse(second.pending)
        assertEquals(listOf("one", "two", "three"), server.recordIds)
        assertEquals("c3", store.load("WeightRecord").changesToken)
    }

    /** A server that answers every item: ids starting `dup` are skipped as already there, `bad` refused, the rest new; totals updated. */
    private class Answering(var failAt: Int? = null) {
        val batches = mutableListOf<Batch>()
        var attempts = 0
        suspend fun send(b: Batch): BatchResponse {
            attempts++
            if (attempts == failAt) throw IllegalStateException("HTTP 503")
            batches += b
            val records = b.records.mapIndexed { i, r ->
                when {
                    r.id.startsWith("dup") -> ItemResult("record", i, "skipped", "same_reading_other_source")
                    r.id.startsWith("bad") -> ItemResult("record", i, "rejected", "malformed")
                    else -> ItemResult("record", i, "inserted")
                }
            }
            val totals = b.aggregates.indices.map { ItemResult("aggregate", it, "updated") }
            return BatchResponse(results = records + totals)
        }
    }

    @Test
    fun `the backfill stores per type what the server holds and what it skipped, refusals not counted as stored`() = runTest {
        val source = FakeSource(pageSize = 10)
        source.records["WeightRecord"] = mutableListOf(
            rec("a", now.minus(Duration.ofDays(1))),
            rec("dup1", now.minus(Duration.ofDays(2))),
            rec("dup2", now.minus(Duration.ofDays(9))),
            rec("bad1", now.minus(Duration.ofDays(12))),
        )
        source.records["StepsRecord"] = mutableListOf(rec("s", now.minus(Duration.ofDays(2)), steps))
        val store = InMemorySyncStore()
        SyncEngine(source, store, Answering()::send, { now }, zone).run(listOf(weight, steps), StateResponse(), far)

        val w = store.load("WeightRecord")
        assertTrue(w.counted)
        assertEquals(1L, w.stored)
        assertEquals(mapOf("same_reading_other_source" to 2L, "malformed" to 1L), w.skipped)
        // Day totals count toward their own type.
        val s = store.load("StepsRecord")
        assertEquals(s.backfillSent, s.stored)
        assertTrue(s.stored > 0)
        assertTrue(s.skipped.isEmpty())
    }

    @Test
    fun `counts survive a failed batch without counting it, and the change log is not counted`() = runTest {
        val source = FakeSource(pageSize = 1)
        source.records["WeightRecord"] = mutableListOf(
            rec("a", now.minus(Duration.ofHours(30))),
            rec("dup", now.minus(Duration.ofDays(10))),
            rec("c", now.minus(Duration.ofDays(20))),
        )
        val store = InMemorySyncStore()
        val server = Answering(failAt = 2)
        runCatching { SyncEngine(source, store, server::send, { now }, zone).run(listOf(weight), StateResponse(), far) }
        assertEquals(1L, store.load("WeightRecord").stored)

        source.changes["WeightRecord"] = ArrayDeque(listOf(ChangesPage(listOf(rec("live", now)), emptyList(), "t9", hasMore = false)))
        SyncEngine(source, store, server::send, { now }, zone).run(listOf(weight), StateResponse(), far)
        val st = store.load("WeightRecord")
        assertTrue(st.backfillDone)
        assertEquals(2L, st.stored)
        assertEquals(mapOf("same_reading_other_source" to 1L), st.skipped)
    }

    @Test
    fun `a batch cut inside a type's pages and then lost counts each record once after the retry`() = runTest {
        val source = FakeSource(pageSize = 2)
        source.records["WeightRecord"] = mutableListOf(rec("w1", now.minus(Duration.ofHours(20))))
        source.records["HeartRateRecord"] = (1..5).map {
            rec("h$it", now.minus(Duration.ofHours(it.toLong())), kind = heartRate)
        }.toMutableList()
        val store = InMemorySyncStore()
        val kinds = listOf(weight, heartRate)
        // Weight and two pages of heart rate share the first request, which
        // ends inside the second page. The request after it is lost, as on a
        // timeout, and the next run sends that page again.
        val server = Answering(failAt = 2)
        val state = StateResponse(limits = Limits(maxItems = 4))
        runCatching { SyncEngine(source, store, server::send, { now }, zone).run(kinds, state, far) }
        assertEquals(listOf("w1", "h1", "h2", "h3"), server.batches.single().records.map { it.id })
        // Saved with the first page: the two records before it, not h3.
        assertEquals(2L, store.load("HeartRateRecord").stored)

        SyncEngine(source, store, server::send, { now }, zone).run(kinds, state, far)
        assertTrue(kinds.all { store.load(it.name).backfillDone })
        assertEquals(1L, store.load("WeightRecord").stored)
        assertEquals(5L, store.load("HeartRateRecord").stored)
        assertEquals(store.load("HeartRateRecord").backfillSent, store.load("HeartRateRecord").stored)
    }

    @Test
    fun `a heart-rate series sent in parts counts as one stored record`() = runTest {
        val source = FakeSource(pageSize = 10)
        source.records["HeartRateRecord"] = mutableListOf(series("workout", now.minus(Duration.ofHours(5)), 12_000))
        val store = InMemorySyncStore()
        val server = Answering()
        SyncEngine(source, store, server::send, { now }, zone).run(listOf(heartRate), StateResponse(), far)

        assertEquals(3, server.batches.flatMap { it.records }.size)
        val st = store.load("HeartRateRecord")
        assertEquals(1L, st.backfillSent)
        assertEquals(1L, st.stored)
    }

    @Test
    fun `a heart-rate series of which the server refused a part counts as partly stored`() = runTest {
        val source = FakeSource(pageSize = 10)
        source.records["HeartRateRecord"] = mutableListOf(series("workout", now.minus(Duration.ofHours(5)), 12_000))
        val store = InMemorySyncStore()
        var batches = 0
        SyncEngine(
            source, store,
            { b -> batches++; BatchResponse(results = b.records.indices.map { if (batches == 2) ItemResult("record", it, "skipped", "unwritable") else ItemResult("record", it, "inserted") }) },
            { now }, zone,
        ).run(listOf(heartRate), StateResponse(), far)

        val st = store.load("HeartRateRecord")
        assertEquals(3, batches)
        assertEquals(Triple(1L, 0L, 1L), Triple(st.backfillSent, st.stored, st.partial))
        assertEquals(1L, ImportProgress.all(setOf("HeartRateRecord"), store.all()).single().partial)
    }

    @Test
    fun `an import begun before the app counted stays marked as not counted`() = runTest {
        val source = FakeSource(pageSize = 10)
        source.records["WeightRecord"] = mutableListOf(rec("a", now.minus(Duration.ofDays(20))))
        val store = InMemorySyncStore()
        store.save(
            "WeightRecord",
            TypeState(changesToken = "t0", backfillCursor = now.minus(Duration.ofDays(14)).toEpochMilli(),
                backfillFloor = now.minus(Duration.ofDays(30)).toEpochMilli(), backfillSent = 40),
        )
        SyncEngine(source, store, Answering()::send, { now }, zone).run(listOf(weight), StateResponse(), far)

        val st = store.load("WeightRecord")
        assertTrue(st.backfillDone)
        assertFalse(st.counted)
    }
}
