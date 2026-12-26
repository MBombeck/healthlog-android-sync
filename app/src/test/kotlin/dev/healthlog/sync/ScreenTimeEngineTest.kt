package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireReread
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.screen.ScreenTimeSource
import dev.healthlog.sync.sync.Batch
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
import java.time.ZoneId
import java.time.ZoneOffset

class ScreenTimeEngineTest {
    private val zone = ZoneOffset.UTC
    private val now = Instant.parse("2026-12-06T08:00:00Z")
    private val far = now.plus(Duration.ofDays(1))
    private val weight = RecordKinds.byName("WeightRecord")!!

    /** The state a 1.50.0 server answers: day totals, no screen time. */
    private val server150 = StateResponse(
        wantedTypes = listOf("WeightRecord"),
        wantedAggregates = listOf("STEPS_COUNT_TOTAL", "ACTIVE_CALORIES_TOTAL", "DISTANCE_TOTAL", "HEART_RATE_BPM"),
    )
    private val server151 = server150.copy(wantedAggregates = server150.wantedAggregates + WireAggregate.SCREEN_TIME)

    /** Health Connect with nothing in it. */
    private class EmptySource : HealthSource {
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) = ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) = RecordsPage(emptyList(), null)
        override suspend fun earliest(kind: RecordKind): Instant? = null
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
    }

    private class FakeScreenTime(var granted: Boolean = true, var apps: Boolean = false) : ScreenTimeSource {
        val asked = mutableListOf<List<LocalDate>>()
        val askedAppLevel = mutableListOf<Boolean>()
        override fun granted() = granted
        override suspend fun appLevel() = apps
        override suspend fun days(days: List<LocalDate>, zone: ZoneId, now: Instant, appLevel: Boolean): List<WireAggregate> {
            asked += days
            askedAppLevel += appLevel
            val today = now.atZone(zone).toLocalDate()
            return days.map {
                WireAggregate(
                    metric = WireAggregate.SCREEN_TIME, day = it.toString(), partial = it == today, computedAt = now.toString(),
                    totalMinutes = 60, eveningMinutes = 10, unlocks = 5, categories = mapOf("social" to 60), appLevel = appLevel,
                )
            }
        }
    }

    private class Server(var refuse: Int? = null, var fail: Int? = null) {
        val batches = mutableListOf<Batch>()
        suspend fun send(b: Batch): BatchResponse? {
            refuse?.let { if (b.aggregates.any { a -> a.metric == WireAggregate.SCREEN_TIME }) throw ApiException.Failed(it, "refused") }
            fail?.let { if (b.aggregates.any { a -> a.metric == WireAggregate.SCREEN_TIME }) throw ApiException.RetryLater(it, null) }
            batches += b
            return null
        }
        val screenDays get() = batches.flatMap { it.aggregates }.filter { it.metric == WireAggregate.SCREEN_TIME }
    }

    private fun engine(store: InMemorySyncStore, server: Server, screen: ScreenTimeSource?, at: Instant = now) =
        SyncEngine(EmptySource(), store, server::send, { at }, zone, screenTime = screen)

    @Test
    fun `a 1_50_0 server gets no screen time`() = runTest {
        val server = Server()
        val screen = FakeScreenTime()
        engine(InMemorySyncStore(), server, screen).run(listOf(weight), server150, far)
        assertTrue(server.screenDays.isEmpty())
        assertTrue(server.batches.flatMap { it.aggregates }.isEmpty())
        assertTrue(screen.asked.isEmpty())
    }

    @Test
    fun `without usage access nothing is read or sent`() = runTest {
        val server = Server()
        val screen = FakeScreenTime(granted = false)
        engine(InMemorySyncStore(), server, screen).run(listOf(weight), server151, far)
        assertTrue(server.screenDays.isEmpty())
        assertTrue(screen.asked.isEmpty())
    }

    @Test
    fun `the first run sends the last seven completed days and today as partial, in the live phase`() = runTest {
        val server = Server()
        engine(InMemorySyncStore(), server, FakeScreenTime()).run(listOf(weight), server151, far)
        val days = server.screenDays
        assertEquals((7L downTo 0L).map { LocalDate.parse("2026-12-06").minusDays(it).toString() }, days.map { it.day })
        assertEquals(listOf(true), days.filter { it.partial == true }.map { it.day == "2026-12-06" })
        assertTrue(server.batches.filter { b -> b.aggregates.any { it.metric == WireAggregate.SCREEN_TIME } }.all { it.phase == Phase.LIVE })
    }

    @Test
    fun `later runs send today, and on the next day yesterday and today`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime()
        engine(store, Server(), screen).run(listOf(weight), server151, far)

        engine(store, Server(), screen, at = now.plus(Duration.ofHours(2))).run(listOf(weight), server151, far)
        assertEquals(listOf(LocalDate.parse("2026-12-06")), screen.asked.last())

        engine(store, Server(), screen, at = now.plus(Duration.ofDays(1))).run(listOf(weight), server151, far)
        assertEquals(listOf(LocalDate.parse("2026-12-06"), LocalDate.parse("2026-12-07")), screen.asked.last())
    }

    @Test
    fun `a refused send moves no day, and the rest of the run goes on`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime()
        engine(store, Server(refuse = 422), screen).run(listOf(weight), server151, far)
        assertNull(store.load(SyncEngine.SCREEN_TIME_STATE).completeThrough)
        assertTrue(store.load("WeightRecord").backfillDone)

        engine(store, Server(), screen, at = now.plus(Duration.ofHours(1))).run(listOf(weight), server151, far)
        assertEquals(8, screen.asked.last().size)
    }

    @Test
    fun `days of phone use the server asks for go out once more, all Android still holds`() = runTest {
        val store = InMemorySyncStore()
        val asks = server151.copy(rereads = mapOf(WireAggregate.SCREEN_TIME to WireReread("k1")))
        engine(store, Server(), FakeScreenTime()).run(listOf(weight), server151, far)
        val server = Server()
        repeat(2) { engine(store, server, FakeScreenTime()).run(listOf(weight), asks, far) }
        // The week and today, then today alone.
        assertEquals(8 + 1, server.screenDays.size)

        // A server that fails on them has not had them yet: the request holds.
        val again = server151.copy(rereads = mapOf(WireAggregate.SCREEN_TIME to WireReread("k2")))
        assertTrue(engine(store, Server(fail = 503), FakeScreenTime()).run(listOf(weight), again, far).screenTimeOpen)
        val back = Server()
        engine(store, back, FakeScreenTime()).run(listOf(weight), again, far)
        assertEquals(8, back.screenDays.size)
    }

    @Test
    fun `a server that fails on the days gets the history all the same, and the days with the next run`() = runTest {
        for (code in listOf(500, 503, 200)) {
            val store = InMemorySyncStore()
            val screen = FakeScreenTime()
            val result = engine(store, Server(fail = code), screen).run(listOf(weight), server151, far)
            assertTrue("$code", result.screenTimeOpen)
            assertFalse("$code", result.backfillPending)
            assertTrue("$code", store.load("WeightRecord").backfillDone)
            assertNull("$code", store.load(SyncEngine.SCREEN_TIME_STATE).completeThrough)

            val server = Server()
            val next = engine(store, server, screen, at = now.plus(Duration.ofHours(1))).run(listOf(weight), server151, far)
            assertFalse("$code", next.screenTimeOpen)
            assertEquals("$code", 8, server.screenDays.size)
        }
    }

    @Test
    fun `asked for fewer requests, or with nothing but the days to send, the run ends`() = runTest {
        for ((code, kinds) in listOf(429 to listOf(weight), 500 to emptyList())) {
            val store = InMemorySyncStore()
            val ended = runCatching { engine(store, Server(fail = code), FakeScreenTime()).run(kinds, server151, far) }
            assertEquals(code, (ended.exceptionOrNull() as? ApiException.RetryLater)?.code)
            assertNull(store.load(SyncEngine.SCREEN_TIME_STATE).completeThrough)
        }
    }

    @Test
    fun `switching app names off sends the whole week again without them`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime(apps = true)
        engine(store, Server(), screen).run(listOf(weight), server151, far)

        screen.apps = false
        val server = Server()
        engine(store, server, screen, at = now.plus(Duration.ofHours(1))).run(listOf(weight), server151, far)
        assertEquals(8, server.screenDays.size)
        assertTrue(server.screenDays.all { it.appLevel == false && it.apps == null })
    }

    @Test
    fun `screen time switched off in HealthLog starts over once it is on again`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime()
        engine(store, Server(), screen).run(listOf(weight), server151, far)
        engine(store, Server(), screen, at = now.plus(Duration.ofHours(1))).run(listOf(weight), server150, far)
        assertNull(store.load(SyncEngine.SCREEN_TIME_STATE).completeThrough)

        engine(store, Server(), screen, at = now.plus(Duration.ofHours(2))).run(listOf(weight), server151, far)
        assertEquals(8, screen.asked.last().size)
    }

    @Test
    fun `with app names off every screen-time item says so and carries no apps`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime(apps = false)
        val servers = List(3) { Server() }
        servers.forEachIndexed { i, server ->
            engine(store, server, screen, at = now.plus(Duration.ofHours(i * 13L))).run(listOf(weight), server151, far)
        }
        val items = servers.flatMap { it.screenDays }
        assertTrue(items.isNotEmpty())
        assertTrue(items.all { it.appLevel == false && it.apps == null })
        assertTrue(screen.askedAppLevel.none { it })
    }

    @Test
    fun `names switched off while a run is at work go out with the run after it`() = runTest {
        val store = InMemorySyncStore()
        val screen = FakeScreenTime(apps = true)
        // The run at work read the old setting.
        engine(store, Server(), screen).run(listOf(weight), server151, far)
        screen.apps = false
        // The run queued behind it by the switch.
        val server = Server()
        engine(store, server, screen, at = now.plus(Duration.ofMinutes(1))).run(listOf(weight), server151, far)
        assertEquals(8, server.screenDays.size)
        assertTrue(server.screenDays.all { it.appLevel == false && it.apps == null })
    }

    @Test
    fun `screen time runs without any Health Connect type`() = runTest {
        val server = Server()
        engine(InMemorySyncStore(), server, FakeScreenTime()).run(emptyList(), server151, far)
        assertEquals(8, server.screenDays.size)
    }
}
