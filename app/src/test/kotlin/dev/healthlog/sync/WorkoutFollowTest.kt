package dev.healthlog.sync

import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireRoutePoint
import dev.healthlog.sync.api.WireWorkoutTotals
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.SyncEngine
import dev.healthlog.sync.sync.TypeState
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** What reaches a workout after it was sent: heart rate, energy and distance written late, and a GPS track Health Connect held back. */
class WorkoutFollowTest {
    private val exercise = RecordKinds.byName("ExerciseSessionRecord")!!
    private var now = Instant.parse("2026-12-08T12:00:00Z")
    private val server = StateResponse(wantedTypes = listOf(exercise.name), capabilities = listOf("workout-detail"), storesRoutes = true)
    private val track = listOf(WireRoutePoint("2026-12-08T06:00:00Z", 51.0, 7.0), WireRoutePoint("2026-12-08T06:10:00Z", 51.1, 7.1))

    /** Health Connect with workouts, some with a track it hands over only while the app is in front. */
    private inner class Watch : HealthSource {
        val sessions = mutableListOf<SourceRecord>()
        val tracks = mutableSetOf<String>()
        val changed = mutableListOf<String>()
        var energy: Double? = null
        var inFront = false

        /** Without the history permission nothing older than this is handed over. */
        var visibleFrom: Instant = Instant.EPOCH

        /** A read that starts before this is refused, which is the other way Health Connect has. */
        var refusedBefore: Instant = Instant.EPOCH

        /** What reading the detail of one workout does to the clock. */
        var onDetail: () -> Unit = {}
        val lookedAt = mutableListOf<String>()

        fun add(id: String, start: Instant, withTrack: Boolean = false) {
            sessions += SourceRecord(
                WireRecord(id = id, type = exercise.name, dataOrigin = "com.example", startTime = start.toString(), endTime = start.plusSeconds(3600).toString()),
            )
            changed += id
            if (withTrack) tracks += id
        }

        private fun seen(s: SourceRecord) = when {
            s.wire.id !in tracks -> s
            inFront -> s.withRoute(track)
            else -> s.withRoute(null)
        }

        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) =
            ChangesPage(sessions.filter { it.wire.id in changed }.map(::seen), emptyList(), token, hasMore = false).also { changed.clear() }
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage {
            if (start < refusedBefore) throw SecurityException("history not granted")
            return RecordsPage(
                sessions.filter { val t = Instant.parse(it.wire.startTime); t >= maxOf(start, visibleFrom) && t < end }.sortedByDescending { it.wire.startTime }.map(::seen), null,
            )
        }
        override suspend fun earliest(kind: RecordKind) = sessions.minOfOrNull { Instant.parse(it.wire.startTime) }
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
        override suspend fun workoutDetail(session: SourceRecord): SourceRecord {
            lookedAt += session.wire.id
            onDetail()
            return energy?.let { session.copy(wire = session.wire.copy(totals = WireWorkoutTotals(energyKcal = it))) } ?: session
        }
    }

    /** A phone whose first import is done. */
    private suspend fun paired() = InMemorySyncStore().apply {
        save(exercise.name, TypeState(changesToken = "t", backfillDone = true, counted = true))
        save(SyncEngine.WORKOUT_DETAIL_STATE, TypeState(backfillDone = true))
        save(SyncEngine.HISTORY_STATE, TypeState(backfillDone = true))
    }

    private suspend fun run(
        watch: Watch,
        store: InMemorySyncStore,
        state: StateResponse = server,
        shared: MutableMap<String, List<WireRoutePoint>> = mutableMapOf(),
        history: Boolean = true,
    ): List<WireRecord> {
        val sent = mutableListOf<WireRecord>()
        SyncEngine(watch, store, { sent += it.records; null }, { now }, ZoneOffset.UTC, sharedRoutes = shared)
            .run(listOf(exercise), state, now.plusSeconds(3600), history)
        return sent
    }

    private suspend fun InMemorySyncStore.openRoutes() = load(SyncEngine.WORKOUT_FOLLOW_STATE).openRoutes.keys

    private fun anHourLater() {
        now = now.plus(Duration.ofHours(1))
    }

    // ------------------------------------------------------------ late heart rate, energy and distance

    @Test
    fun `energy that arrives after the workout sends it once more, and then no more`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofHours(6))) }
        val store = paired()
        assertNull(run(watch, store).single().totals)

        anHourLater()
        watch.energy = 410.0
        assertEquals(410.0, run(watch, store).single().totals!!.energyKcal!!, 0.0)

        anHourLater()
        assertTrue(run(watch, store).isEmpty())
    }

    @Test
    fun `a workout is looked at for two days and by a server that takes its detail only`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofHours(6))) }
        val old = paired()
        assertEquals(1, run(watch, old, server.copy(capabilities = emptyList())).size)
        anHourLater()
        watch.energy = 410.0
        assertTrue(run(watch, old, server.copy(capabilities = emptyList())).isEmpty())
        assertTrue(watch.lookedAt.isEmpty())

        watch.changed += "run"
        val store = paired()
        run(watch, store)
        now = now.plus(Duration.ofDays(2))
        watch.energy = 500.0
        assertTrue(run(watch, store).isEmpty())
        assertTrue(store.load(SyncEngine.WORKOUT_FOLLOW_STATE).sessions.isEmpty())
    }

    @Test
    fun `with many workouts each gets its turn`() = runTest {
        val watch = Watch().apply { (1..7).forEach { add("w$it", now.minus(Duration.ofHours(it.toLong()))) } }
        val store = paired()
        run(watch, store)
        watch.lookedAt.clear()
        repeat(2) {
            anHourLater()
            run(watch, store)
        }
        assertEquals(2 * SyncEngine.FOLLOW_PER_RUN, watch.lookedAt.size)
        assertEquals(7, watch.lookedAt.toSet().size)
    }

    // ------------------------------------------------------------ GPS tracks

    @Test
    fun `a track held back in the background goes out the next time the app is open, once`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofHours(6)), withTrack = true) }
        val store = paired()
        assertNull(run(watch, store).single().route)
        assertEquals(setOf("run"), store.openRoutes())

        anHourLater()
        assertTrue(run(watch, store).isEmpty())
        assertEquals(setOf("run"), store.openRoutes())

        anHourLater()
        watch.inFront = true
        assertEquals(track, run(watch, store).single().route)
        assertTrue(store.openRoutes().isEmpty())

        // In the background again, late energy does not put the track back on the list.
        anHourLater()
        watch.inFront = false
        watch.energy = 410.0
        assertNull(run(watch, store).single().route)
        assertTrue(store.openRoutes().isEmpty())
    }

    @Test
    fun `a history imported in the background gets its tracks later`() = runTest {
        val watch = Watch().apply {
            add("spring", now.minus(Duration.ofDays(200)), withTrack = true)
            add("autumn", now.minus(Duration.ofDays(60)), withTrack = true)
            add("indoors", now.minus(Duration.ofDays(50)))
            changed.clear()
        }
        val store = InMemorySyncStore()
        assertEquals(3, run(watch, store).size)
        assertEquals(setOf("spring", "autumn"), store.openRoutes())

        watch.inFront = true
        val sent = run(watch, store)
        assertEquals(listOf("autumn", "spring"), sent.map { it.id })
        sent.forEach { assertNotNull(it.route) }
        assertTrue(store.openRoutes().isEmpty())
    }

    @Test
    fun `more tracks than one run fetches are left to a run soon after`() = runTest {
        val count = SyncEngine.ROUTES_PER_RUN + 3
        val watch = Watch().apply { (1..count).forEach { add("w$it", now.minus(Duration.ofDays(3L + it)), withTrack = true) } }
        val store = paired()
        suspend fun result() = SyncEngine(watch, store, { null }, { now }, ZoneOffset.UTC).run(listOf(exercise), server, now.plusSeconds(3600))
        // Held back, there is no use in asking again soon.
        assertFalse(result().pending)
        watch.inFront = true
        assertTrue(result().pending)
        assertEquals(3, store.openRoutes().size)
        assertFalse(result().pending)
        assertTrue(store.openRoutes().isEmpty())
    }

    @Test
    fun `an install that read its workouts before the list existed reads them once more to fill it`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofDays(60)), withTrack = true); changed.clear() }
        val store = InMemorySyncStore().apply {
            save(exercise.name, TypeState(changesToken = "kept", backfillDone = true, counted = true))
            save("WorkoutDetail", TypeState(backfillDone = true))
        }
        assertEquals(1, run(watch, store).size)
        assertEquals(setOf("run"), store.openRoutes())
        assertEquals("kept", store.load(exercise.name).changesToken)
        assertTrue(run(watch, store).isEmpty())
    }

    @Test
    fun `a track given for one workout goes out, the others wait`() = runTest {
        val watch = Watch().apply {
            add("given", now.minus(Duration.ofDays(9)), withTrack = true)
            add("newer", now.minus(Duration.ofDays(3)), withTrack = true)
        }
        val store = paired()
        run(watch, store)
        val shared = mutableMapOf("given" to track)
        val sent = run(watch, store, shared = shared)
        assertEquals(listOf("given" to track), sent.map { it.id to it.route })
        assertEquals(setOf("newer"), store.openRoutes())

        // It went out once. Changed later, the workout has a new track, which waits again.
        assertTrue(shared.isEmpty())
        watch.changed += "given"
        assertNull(run(watch, store, shared = shared).single().route)
        assertEquals(setOf("given", "newer"), store.openRoutes())
    }

    @Test
    fun `without the history permission a given track goes out for as long as its workout can be read`() = runTest {
        val watch = Watch().apply {
            add("too old", now.minus(Duration.ofDays(90)), withTrack = true)
            add("given", now.minus(Duration.ofDays(45)), withTrack = true)
            add("newer", now.minus(Duration.ofDays(3)), withTrack = true)
        }
        val store = paired()
        run(watch, store)
        // Allowed two months ago, so Health Connect hands over what is older than thirty days, but not everything.
        watch.visibleFrom = now.minus(Duration.ofDays(60))
        val shared = mutableMapOf("too old" to track, "given" to track)
        assertEquals(listOf("given"), run(watch, store, shared = shared, history = false).map { it.id })
        assertEquals(setOf("too old", "newer"), store.openRoutes())

        // The one out of reach holds the others back no more than it asks for another run soon.
        watch.inFront = true
        assertEquals(listOf("newer"), run(watch, store, shared = shared, history = false).map { it.id })
        val result = SyncEngine(watch, store, { null }, { now }, ZoneOffset.UTC, sharedRoutes = shared)
            .run(listOf(exercise), server, now.plusSeconds(3600), history = false)
        assertFalse(result.pending)
        assertEquals(setOf("too old"), store.openRoutes())
    }

    @Test
    fun `a server that does not say whether it keeps tracks is sent none, and the list stays`() = runTest {
        val silent = server.copy(storesRoutes = null)
        assertFalse(silent.takesRoutes)
        val watch = Watch().apply { inFront = true; add("run", now.minus(Duration.ofDays(3)), withTrack = true) }
        val store = paired()
        assertNull(run(watch, store, silent).single().route)
        assertEquals(setOf("run"), store.openRoutes())
        assertTrue(run(watch, store, silent).isEmpty())

        assertEquals(track, run(watch, store).single().route)
        assertTrue(store.openRoutes().isEmpty())
    }

    @Test
    fun `while the account keeps no tracks none leaves the phone, and none is lost`() = runTest {
        val watch = Watch().apply { inFront = true; add("run", now.minus(Duration.ofDays(3)), withTrack = true) }
        val store = paired()
        val off = server.copy(storesRoutes = false)
        assertNull(run(watch, store, off).single().route)
        assertTrue(run(watch, store, off).isEmpty())
        assertEquals(setOf("run"), store.openRoutes())

        assertEquals(track, run(watch, store, server.copy(storesRoutes = true)).single().route)
    }

    @Test
    fun `a workout deleted in Health Connect leaves the list, one that cannot be read does not`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofDays(60)), withTrack = true) }
        val store = paired()
        run(watch, store)
        watch.sessions.clear()
        val engine = SyncEngine(watch, store, { null }, { now }, ZoneOffset.UTC)
        engine.run(listOf(exercise), server, now.plusSeconds(3600), history = false)
        assertEquals(setOf("run"), store.openRoutes())
        engine.run(listOf(exercise), server, now.plusSeconds(3600), history = true)
        assertTrue(store.openRoutes().isEmpty())
    }

    @Test
    fun `an old workout Health Connect refuses without the history permission waits, and the run goes on`() = runTest {
        val watch = Watch().apply { add("old", now.minus(Duration.ofDays(45)), withTrack = true) }
        val store = paired()
        run(watch, store)
        watch.inFront = true
        watch.refusedBefore = now.minus(Duration.ofDays(30))
        assertTrue(run(watch, store, history = false).isEmpty())
        assertEquals(setOf("old"), store.openRoutes())

        // With the permission a refusal is one of the workouts themselves, and the run says so.
        assertTrue(runCatching { run(watch, store) }.exceptionOrNull() is SecurityException)
        watch.refusedBefore = Instant.EPOCH
        assertEquals(track, run(watch, store).single().route)
    }

    @Test
    fun `a history full of workouts ends soon after the time is up`() = runTest {
        val watch = Watch().apply {
            repeat(3 * 365) { add("w$it", now.minus(Duration.ofHours(24L * it + 3))) }
            changed.clear()
            onDetail = { now = now.plusMillis(500) }
        }
        val deadline = now.plusSeconds(120)
        val result = SyncEngine(watch, InMemorySyncStore(), { null }, { now }, ZoneOffset.UTC).run(listOf(exercise), server, deadline)
        assertTrue(result.backfillPending)
        assertTrue("$now", now < deadline.plusSeconds(20))
    }

    @Test
    fun `a failed request keeps the track on the list`() = runTest {
        val watch = Watch().apply { add("run", now.minus(Duration.ofDays(3)), withTrack = true) }
        val store = paired()
        run(watch, store)
        watch.inFront = true
        runCatching {
            SyncEngine(watch, store, { throw IllegalStateException("HTTP 503") }, { now }, ZoneOffset.UTC)
                .run(listOf(exercise), server, now.plusSeconds(3600))
        }
        assertEquals(setOf("run"), store.openRoutes())
        assertEquals(track, run(watch, store).single().route)
    }
}
