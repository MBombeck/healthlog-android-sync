package dev.healthlog.sync

import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.Limits
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireReread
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
    private val water = RecordKinds.byName("HydrationRecord")!!
    private val basal = RecordKinds.byName("BasalMetabolicRateRecord")!!

    /**
     * Health Connect with one record a line. Without the history permission it
     * leaves out what is older than [visibleFrom]. It has a resting energy for
     * every day it is asked for, as Android 14 and later do.
     */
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
            if (kind.name == "BasalMetabolicRateRecord") {
                generateSequence(from) { it.plusDays(1) }.takeWhile { it <= to }
                    .map { WireAggregate.dayTotal(WireAggregate.BASAL_CALORIES, it, 1_500_000.0, null) }.toList()
            } else visible(kind).groupBy { at(it).atZone(ZoneOffset.UTC).toLocalDate() }.filterKeys { it in from..to }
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
        fun cleared() = totals().filterValues { it == 0.0 }.keys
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
        // Above the gap only what was written since the last sync, which is nothing here.
        assertEquals(listOf("late that day", "early that day", "old"), server.ids())
        val st = store.load("WeightRecord")
        assertTrue(st.backfillDone)
        assertNull(st.missingBelow)

        val again = Server()
        run(phone, store, again)
        assertTrue(again.ids().isEmpty())
    }

    @Test
    fun `history allowed while an expired token's read is open still brings what is older`() = runTest {
        val phone = cutOff(weight).apply { expired = true }
        val floor = Instant.parse("2026-10-29T00:00:00Z").toEpochMilli()
        val store = InMemorySyncStore().apply {
            save("WeightRecord", TypeState(changesToken = "t9", lastSyncedAt = daysAgo(3).toEpochMilli(), backfillCursor = floor, backfillFloor = floor, backfillDone = true))
        }
        val server = Server(failAt = 1)
        runCatching { run(phone, store, server, history = false) }
        assertFalse(store.load("WeightRecord").backfillDone)

        phone.visibleFrom = Instant.EPOCH
        run(phone, store, server)
        assertEquals(listOf("new", "late that day", "early that day", "old"), server.ids())
        assertTrue(store.load("WeightRecord").backfillDone)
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

    // ------------------------------------------------------------ the server asks for a type again

    private fun asks(key: String, from: Instant? = null, type: String = "WeightRecord") =
        StateResponse(rereads = mapOf(type to WireReread(key, from?.toString())))

    /** A history of three weights, all on the server. */
    private suspend fun imported(kind: RecordKind = weight): Pair<Phone, InMemorySyncStore> {
        val phone = Phone().apply { records += listOf(rec("new", daysAgo(2), kind), rec("mid", daysAgo(20), kind), rec("old", daysAgo(400), kind)) }
        return phone to InMemorySyncStore().also { run(phone, it, Server(), kind) }
    }

    @Test
    fun `the state's requests are read, and a server without them asks for nothing`() {
        fun state(json: String) = WireJson.decodeFromString(StateResponse.serializer(), json)
        assertEquals(
            mapOf("WeightRecord" to WireReread("k", null), "STEPS_COUNT_TOTAL" to WireReread("l", "2026-11-01T00:00:00.000Z")),
            state("""{"rereads":{"WeightRecord":{"key":"k","from":null},"STEPS_COUNT_TOTAL":{"key":"l","from":"2026-11-01T00:00:00.000Z"}}}""").rereads,
        )
        assertTrue(state("{}").rereads.isEmpty())
    }

    @Test
    fun `a type the server asks for is read once per request, from where it says, and keeps its token and counts`() = runTest {
        val (phone, store) = imported()
        val before = store.load("WeightRecord")
        val server = Server()
        assertFalse(run(phone, store, server, state = asks("k1", daysAgo(25))).backfillPending)
        assertEquals(listOf("new", "mid"), server.ids())
        assertTrue(server.batches.all { it.phase == Phase.BACKFILL })
        val st = store.load("WeightRecord")
        assertEquals(before.changesToken, st.changesToken)
        assertEquals(before.ownStart, st.ownStart)
        assertEquals(before.backfillSent to before.stored, st.backfillSent to st.stored)

        // The server goes on asking the same: nothing more goes out.
        repeat(3) { run(phone, store, server, state = asks("k1", daysAgo(25))) }
        assertEquals(2, server.ids().size)
        // A new request is a new read, this one of everything.
        run(phone, store, server, state = asks("k2"))
        assertEquals(listOf("new", "mid", "new", "mid", "old"), server.ids())
        // And a server that stops asking gets what it always got.
        run(phone, store, server)
        assertEquals(5, server.ids().size)
    }

    @Test
    fun `the other types stay as they are`() = runTest {
        val (phone, store) = imported()
        phone.records += rec("walk", daysAgo(3), steps)
        run(phone, store, Server(), steps)
        val before = store.load("StepsRecord")
        val server = Server()
        SyncEngine(phone, store, server::send, { now }, ZoneOffset.UTC).run(listOf(weight, steps), asks("k1"), far)
        assertEquals(listOf("new", "mid", "old"), server.ids())
        assertTrue(server.totals().isEmpty())
        assertEquals(before.copy(lastSyncedAt = null), store.load("StepsRecord").copy(lastSyncedAt = null))
    }

    @Test
    fun `a request survives a run that breaks off and is not taken twice`() = runTest {
        val (phone, store) = imported()
        val state = asks("k1")
        val server = Server(failAt = 2)
        runCatching { run(phone, store, server, state = state) }
        assertEquals(listOf("new"), server.ids())
        // A new engine on what is stored, as after a restart of the app.
        assertFalse(run(phone, store, server, state = state).backfillPending)
        assertEquals(listOf("new", "mid", "old"), server.ids())
        run(phone, store, server, state = state)
        assertEquals(3, server.ids().size)
    }

    @Test
    fun `a server that asks with a new key every time does not keep a read from ending`() = runTest {
        val (phone, store) = imported()
        val server = Server(failAt = 2)
        runCatching { run(phone, store, server, state = asks("k1")) }
        run(phone, store, server, state = asks("k2"))
        assertEquals("k1 is read to its end first", listOf("new", "mid", "old"), server.ids())
        assertTrue(store.load("WeightRecord").backfillDone)
        run(phone, store, server, state = asks("k2"))
        assertEquals(6, server.ids().size)
    }

    @Test
    fun `a type that is read for the first time is not read again on top`() = runTest {
        val phone = Phone().apply { records += rec("a", daysAgo(2)) }
        val store = InMemorySyncStore()
        val server = Server()
        repeat(3) { run(phone, store, server, state = asks("k1")) }
        assertEquals(listOf("a"), server.ids())
        assertEquals(1L, store.load("WeightRecord").stored)
    }

    @Test
    fun `without the history permission a request is met as far as the phone may read, and the rest once it may`() = runTest {
        val (phone, store) = imported()
        phone.visibleFrom = daysAgo(30)
        val server = Server()
        run(phone, store, server, history = false, state = asks("k1"))
        assertEquals(listOf("new", "mid"), server.ids())
        run(phone, store, server, history = false, state = asks("k1"))
        assertEquals("no read of the same again", 2, server.ids().size)

        phone.visibleFrom = Instant.EPOCH
        run(phone, store, server, state = asks("k1"))
        assertEquals(listOf("new", "mid", "old"), server.ids())
        run(phone, store, server, state = asks("k1"))
        assertEquals(3, server.ids().size)
    }

    @Test
    fun `without the history permission a request within its reach leaves nothing for later`() = runTest {
        val (phone, store) = imported()
        phone.visibleFrom = daysAgo(30)
        run(phone, store, Server(), history = false, state = asks("k1", daysAgo(5)))
        assertNull(store.load("WeightRecord").missingBelow)
    }

    @Test
    fun `a day total is asked for by its metric, and a day cut in half by the missing permission stays out`() = runTest {
        val phone = cutOff(steps).apply { visibleFrom = Instant.EPOCH }
        val store = InMemorySyncStore()
        run(phone, store, Server(), steps)
        phone.visibleFrom = daysAgo(30)
        val server = Server()
        run(phone, store, server, steps, history = false, state = asks("k1", type = WireAggregate.STEPS))
        assertEquals(mapOf("2026-11-26" to 1000.0), server.totals())
    }

    // ------------------------------------------------------------ deletions of summed types

    private val summed = RecordKinds.all.filter { it.summed && HealthConnectSource.dailyMetric(it) != null }
    private val live = TypeState(
        changesToken = "t0", lastSyncedAt = now.toEpochMilli(), backfillDone = true,
        backfillFloor = Instant.parse("2026-11-01T00:00:00Z").toEpochMilli(),
    )
    private val settled = TypeState(backfillDone = true)

    private fun Phone.deleted(vararg ids: String) = apply { page = ChangesPage(emptyList(), ids.toList(), "t1", hasMore = false) }

    @Test
    fun `a deletion corrects the day total of every summed type for thirty days`() = runTest {
        for (kind in summed) {
            // One of two records of a day three weeks back is gone.
            val phone = Phone().apply { records += rec("left", daysAgo(21), kind) }.deleted("gone")
            val store = InMemorySyncStore().apply { save(kind.name, live) }
            val server = Server()
            run(phone, store, server, kind)
            assertEquals(kind.name, if (kind == basal) 1_500_000.0 else 1000.0, server.totals()["2026-11-07"]!!, 0.0)
            assertEquals(kind.name, "t1", store.load(kind.name).changesToken)
        }
    }

    @Test
    fun `a day left without water is cleared, back to where this phone's history starts, and no other type sends a 0`() = runTest {
        for (kind in summed) {
            val phone = Phone().apply { records += rec("left", daysAgo(3), kind) }.deleted("gone")
            val store = InMemorySyncStore().apply { save(kind.name, live) }
            val server = Server()
            run(phone, store, server, kind)
            if (kind == water) {
                assertEquals(28, server.totals().size)
                assertEquals("2026-11-01", server.cleared().min())
                assertEquals(1000.0, server.totals()["2026-11-25"]!!, 0.0)
            } else {
                assertEquals(kind.name, emptySet<String>(), server.cleared())
                assertEquals(kind.name, "2026-11-25", server.totals().keys.min())
            }
        }
    }

    @Test
    fun `a type that was empty when the phone was paired clears nothing from before that day`() = runTest {
        // Another phone sent the water before the twentieth. Released versions kept no start for an empty history.
        val phone = Phone().deleted("gone")
        val store = InMemorySyncStore().apply {
            save("HydrationRecord", live.copy(backfillFloor = null, backfillCursor = Instant.parse("2026-11-20T00:00:00Z").toEpochMilli()))
        }
        val server = Server()
        run(phone, store, server, water)
        assertEquals("2026-11-20", server.cleared().min())
        assertEquals("2026-11-28", server.cleared().max())
    }

    @Test
    fun `a deletion before the first import has begun clears nothing`() = runTest {
        // The first run took the token and then broke off.
        val phone = Phone().deleted("gone")
        val store = InMemorySyncStore().apply {
            save("HydrationRecord", TypeState(changesToken = "t0", lastSyncedAt = now.toEpochMilli(), backfillCursor = Instant.parse("2026-11-29T00:00:00Z").toEpochMilli()))
        }
        val server = Server()
        run(phone, store, server, water)
        assertTrue(server.batches.isEmpty())
        assertEquals("t1", store.load("HydrationRecord").changesToken)
    }

    @Test
    fun `resting energy is never sent for a day before the first record of it`() = runTest {
        // Paired a year ago, a scale that writes it since a week.
        val paired = live.copy(backfillFloor = daysAgo(365).toEpochMilli())
        val deletion = Phone().apply { records += rec("first", daysAgo(7), basal) }.deleted("wrong")
        val gap = Phone().apply { records += rec("first", daysAgo(7), basal); expired = true }
        for ((phone, state) in listOf(deletion to paired, gap to paired.copy(lastSyncedAt = lastSync.toEpochMilli()))) {
            val store = InMemorySyncStore().apply { save(basal.name, state); save(SyncEngine.HISTORY_STATE, settled) }
            val server = Server()
            run(phone, store, server, basal)
            assertEquals("2026-11-21", server.totals().keys.min())
        }

        // Its only record is gone: Health Connect still has a figure for every day.
        val store = InMemorySyncStore().apply { save(basal.name, paired); save(SyncEngine.HISTORY_STATE, settled) }
        val server = Server()
        run(Phone().deleted("only"), store, server, basal)
        assertTrue(server.batches.isEmpty())
    }

    @Test
    fun `resting energy goes out for every day that has ended, with a new record or without`() = runTest {
        // A scale that wrote it once, five days ago; the last sync was the day before yesterday.
        val phone = Phone().apply { records += rec("weighed", daysAgo(5), basal) }
        val store = InMemorySyncStore().apply {
            save(basal.name, live.copy(lastSyncedAt = daysAgo(2).toEpochMilli()))
            save(SyncEngine.HISTORY_STATE, settled)
        }
        val server = Server()
        run(phone, store, server, basal)
        assertEquals(setOf("2026-11-26", "2026-11-27"), server.totals().keys)

        // Once: the next run of the same day has nothing to add. Nor has a type that needs a record for its total.
        val again = Server()
        run(phone, store, again, basal)
        assertTrue(again.batches.isEmpty())
        store.save(steps.name, live.copy(lastSyncedAt = daysAgo(2).toEpochMilli()))
        run(phone, store, again, steps)
        assertTrue(again.batches.isEmpty())
    }

    @Test
    fun `without the history permission a day that only looks empty is not cleared`() = runTest {
        val phone = Phone().apply { visibleFrom = daysAgo(30); expired = true }
        val store = InMemorySyncStore().apply {
            save("HydrationRecord", live.copy(lastSyncedAt = lastSync.toEpochMilli(), backfillFloor = daysAgo(300).toEpochMilli()))
        }
        val server = Server()
        run(phone, store, server, water, history = false)
        assertEquals("2026-10-30", server.cleared().min())
    }

    @Test
    fun `reading again after an expired token clears thirty days before the gap, but nothing from before this phone`() = runTest {
        // Another phone sent the days before the first of October; one old entry came to this phone later.
        val phone = Phone().apply { records += rec("old", daysAgo(400), water) }
        val paired = Instant.parse("2026-10-01T00:00:00Z").toEpochMilli()
        for ((floor, first) in listOf(paired to "2026-10-01", daysAgo(400).toEpochMilli() to "2026-09-15")) {
            phone.expired = true
            val store = InMemorySyncStore().apply {
                save("HydrationRecord", live.copy(lastSyncedAt = lastSync.toEpochMilli(), backfillFloor = floor))
                save(SyncEngine.HISTORY_STATE, settled)
            }
            val server = Server()
            run(phone, store, server, water)
            assertEquals(first, server.cleared().min())
            assertEquals("2026-11-28", server.cleared().max())
            assertEquals(1000.0, server.totals()["2025-10-24"]!!, 0.0)
        }
    }

    @Test
    fun `what Health Connect deleted by itself for its age is neither recounted nor cleared`() = runTest {
        // Kept for three months: of the day ninety days back only the evening is left, and nothing before it.
        for (kind in listOf(steps, water)) {
            val phone = Phone().apply {
                records += rec("evening", daysAgo(90).plus(Duration.ofHours(6)), kind)
                records += rec("next day", daysAgo(89), kind)
                expired = true
            }
            val store = InMemorySyncStore().apply {
                // Not run for so long that the days before the gap are gone too.
                save(kind.name, live.copy(lastSyncedAt = daysAgo(100).toEpochMilli(), backfillFloor = daysAgo(400).toEpochMilli()))
                save(SyncEngine.HISTORY_STATE, settled)
            }
            val server = Server()
            run(phone, store, server, kind)
            assertEquals(kind.name, "2026-08-31", server.totals().keys.min())
            assertEquals(kind.name, 1000.0, server.totals()["2026-08-31"]!!, 0.0)
            assertEquals(kind.name, kind == water, "2026-09-01" in server.cleared())
        }
    }

    @Test
    fun `water deleted altogether during the gap is cleared as far back as Health Connect keeps it for certain`() = runTest {
        val phone = Phone().apply { expired = true }
        val store = InMemorySyncStore().apply {
            save("HydrationRecord", live.copy(lastSyncedAt = daysAgo(100).toEpochMilli(), backfillFloor = daysAgo(400).toEpochMilli()))
            save(SyncEngine.HISTORY_STATE, settled)
        }
        val server = Server()
        run(phone, store, server, water)
        assertEquals("2026-08-31", server.cleared().min())
        assertEquals("2026-11-28", server.cleared().max())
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
