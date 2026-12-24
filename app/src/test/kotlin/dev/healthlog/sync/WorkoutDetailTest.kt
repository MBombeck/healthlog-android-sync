package dev.healthlog.sync

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.response.ReadRecordsResponse
import androidx.health.connect.client.units.Length
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireSample
import dev.healthlog.sync.api.WireWorkoutTotals
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.SyncEngine
import dev.healthlog.sync.sync.TypeState
import dev.healthlog.sync.sync.withoutWorkoutDetail
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** An exercise session's sums, heart-rate curve and route, and the servers that do and don't take them. */
class WorkoutDetailTest {
    private val start = Instant.parse("2026-12-08T06:00:00Z")
    private val off = ZoneOffset.ofHours(1)
    private val uuid = "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c"
    private val exercise = RecordKinds.byName("ExerciseSessionRecord")!!

    private fun run(route: ExerciseRoute? = null, segments: List<ExerciseSegment> = emptyList()) = ExerciseSessionRecord(
        startTime = start, startZoneOffset = off, endTime = start.plusSeconds(3600), endZoneOffset = off,
        metadata = Metadata.activelyRecordedWithId(uuid, Device(type = Device.TYPE_WATCH)),
        exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, title = null, notes = null,
        segments = segments, laps = emptyList(), exerciseRoute = route,
    )

    @Test
    fun `a long route is thinned evenly, keeping where it began and ended, and counts against the batch`() {
        val points = (0 until 3_000).map {
            ExerciseRoute.Location(start.plusMillis(it * 1_000L), 51.4 + it * 1e-5, 7.2, altitude = Length.meters(100.0))
        }
        val record = run(route = ExerciseRoute(points))
        val wire = RecordEncoder.encode(exercise, record)!!
        val route = wire.route!!
        assertEquals(RecordEncoder.MAX_WORKOUT_POINTS, route.size)
        assertEquals(start.toString(), route.first().time)
        assertEquals(start.plusSeconds(2_999).toString(), route.last().time)
        assertEquals(100.0, route.first().alt!!, 0.0)
        assertEquals(RecordEncoder.MAX_WORKOUT_POINTS, RecordEncoder.sampleCount(record))
    }

    /** A Health Connect that refuses every read and keeps count of what it was asked. */
    private val asked = mutableListOf<String>()
    private val refusing = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HealthConnectClient::class.java)) { _, method, _ ->
        asked += method.name
        throw SecurityException("not allowed")
    } as HealthConnectClient

    @Test
    fun `a workout is not read for a type of a group the user switched off`() = runTest {
        val session = SourceRecord(RecordEncoder.encode(exercise, run())!!)
        assertEquals(session, HealthConnectSource(refusing).workoutDetail(session))
        // All at once, and after a refusal each for itself.
        assertEquals(6, asked.count { it == "aggregate" })
        assertEquals(1, asked.count { it == "readRecords" })

        asked.clear()
        val body = RecordKinds.all.filter { it.group == DataGroup.BODY }.map { it.type }.toSet()
        HealthConnectSource(refusing, leftOut = body).workoutDetail(session)
        assertEquals(List(1 + 4) { "aggregate" }, asked)

        asked.clear()
        HealthConnectSource(refusing, leftOut = RecordKinds.all.filter { it.inWorkouts }.map { it.type }.toSet()).workoutDetail(session)
        assertEquals(emptyList<String>(), asked)
    }

    @Test
    fun `a workout costs two of Health Connect's metered reads`() = runTest {
        val nothing = AggregationResult::class.java.constructors.first { it.parameterCount == 3 }
            .newInstance(emptyMap<String, Long>(), emptyMap<String, Double>(), emptySet<Any>())
        val empty = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HealthConnectClient::class.java)) { _, method, _ ->
            asked += method.name
            if (method.name == "aggregate") nothing else ReadRecordsResponse(emptyList<HeartRateRecord>(), null)
        } as HealthConnectClient
        val session = SourceRecord(RecordEncoder.encode(exercise, run())!!)
        assertEquals(session, HealthConnectSource(empty).workoutDetail(session))
        assertEquals(listOf("aggregate", "readRecords"), asked)
    }

    @Test
    fun `a heart-rate record that cannot be read costs the workout its curve and nothing else, a spent quota ends the run`() = runTest {
        val sums = AggregationResult::class.java.constructors.first { it.parameterCount == 3 }
            .newInstance(mapOf(StepsRecord.COUNT_TOTAL.metricKey to 900L), emptyMap<String, Double>(), emptySet<Any>())
        fun client(failure: Exception) = Proxy.newProxyInstance(javaClass.classLoader, arrayOf(HealthConnectClient::class.java)) { _, method, _ ->
            if (method.name == "aggregate") sums else throw failure
        } as HealthConnectClient
        val session = SourceRecord(RecordEncoder.encode(exercise, run())!!)
        val full = HealthConnectSource(client(IllegalArgumentException("bpm must not be less than 1"))).workoutDetail(session)
        assertEquals(900L, full.wire.totals!!.steps)
        assertNull(full.wire.samples)

        val spent = IllegalStateException("API call quota exceeded")
        assertEquals(spent, runCatching { HealthConnectSource(client(spent)).workoutDetail(session) }.exceptionOrNull())
    }

    @Test
    fun `a track Health Connect holds back is told apart from no track at all`() {
        val record = run()
        assertFalse(RecordEncoder.routeWithheld(record))
        // Only the client itself can build a session with this answer.
        ExerciseSessionRecord::class.java.getDeclaredField("exerciseRouteResult").apply { isAccessible = true }
            .set(record, ExerciseRouteResult.ConsentRequired())
        assertTrue(RecordEncoder.routeWithheld(record))
        assertNull(RecordEncoder.encode(exercise, record)!!.route)
    }

    @Test
    fun `pauses add up from the session's pause segments`() {
        val pause = ExerciseSegment(start.plusSeconds(600), start.plusSeconds(720), ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE)
        val pause2 = ExerciseSegment(start.plusSeconds(1800), start.plusSeconds(1830), ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE)
        val wire = RecordEncoder.encode(exercise, run(segments = listOf(pause, pause2)))!!
        assertEquals(150L, wire.totals!!.pauseSec)
        assertNull(RecordEncoder.encode(exercise, run())!!.totals)
    }

    @Test
    fun `a session without a route sends none and weighs nothing`() {
        val record = run()
        assertNull(RecordEncoder.encode(exercise, record)!!.route)
        assertEquals(0, RecordEncoder.sampleCount(record))
    }

    @Test
    fun `a server without workout-detail gets the session as before and every heart-rate series whole`() {
        val session = WireRecord(
            id = "s", type = "ExerciseSessionRecord", totals = WireWorkoutTotals(pauseSec = 10),
            samples = listOf(WireSample("2026-12-08T06:00:00Z", 120.0)),
            route = listOf(dev.healthlog.sync.api.WireRoutePoint("2026-12-08T06:00:00Z", 51.0, 7.0)),
        )
        val heart = WireRecord(id = "h", type = "HeartRateRecord", samples = listOf(WireSample("2026-12-08T06:00:00Z", 60.0)))
        val stripped = Batch(listOf(session, heart), emptyList(), emptyList()).withoutWorkoutDetail()
        assertNull(stripped.records[0].totals)
        assertNull(stripped.records[0].samples)
        assertNull(stripped.records[0].route)
        assertEquals(heart, stripped.records[1])
    }

    private class Sessions(val session: SourceRecord) : HealthSource {
        var detailCalls = 0
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) = ChangesPage(listOf(session), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) = RecordsPage(emptyList(), null)
        override suspend fun earliest(kind: RecordKind): Instant? = null
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
        override suspend fun workoutDetail(session: SourceRecord): SourceRecord {
            detailCalls++
            val totals = (session.wire.totals ?: WireWorkoutTotals()).copy(energyKcal = 410.0, heartRateAvg = 142.0)
            return SourceRecord(session.wire.copy(totals = totals, samples = listOf(WireSample(session.wire.startTime!!, 140.0))), 1)
        }
    }

    private suspend fun sent(capabilities: List<String>): Pair<WireRecord, Int> {
        val wire = RecordEncoder.encode(
            exercise,
            run(segments = listOf(ExerciseSegment(start.plusSeconds(60), start.plusSeconds(90), ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE))),
        )!!
        val source = Sessions(SourceRecord(wire))
        val store = InMemorySyncStore().apply { save(exercise.name, TypeState(changesToken = "t", backfillDone = true, counted = true)) }
        val batches = mutableListOf<Batch>()
        val now = start.plus(Duration.ofDays(1))
        SyncEngine(source, store, { batches += it; null }, { now }, ZoneOffset.UTC)
            .run(listOf(exercise), StateResponse(wantedTypes = listOf(exercise.name), capabilities = capabilities), now.plusSeconds(3600))
        return batches.flatMap { it.records }.single() to source.detailCalls
    }

    @Test
    fun `a 1_50 server is never asked for the sums and gets no new key`() = runTest {
        val (session, calls) = sent(listOf("record-origin", "record-detail"))
        assertEquals(0, calls)
        assertNull(session.totals)
        assertNull(session.samples)
        assertNull(session.route)
    }

    @Test
    fun `a server with workout-detail gets the sums, the pause and the heart-rate curve`() = runTest {
        val (session, calls) = sent(listOf("record-origin", "record-detail", "workout-detail"))
        assertEquals(1, calls)
        val totals = session.totals!!
        assertEquals(410.0, totals.energyKcal!!, 0.0)
        assertEquals(142.0, totals.heartRateAvg!!, 0.0)
        assertEquals(30L, totals.pauseSec)
        assertTrue(session.samples!!.isNotEmpty())
    }

    @Test
    fun `thinning keeps short lists whole`() {
        assertEquals(listOf(1, 2, 3), RecordEncoder.thin(listOf(1, 2, 3), 5))
        assertEquals(listOf(0, 5, 10), RecordEncoder.thin((0..10).toList(), 3))
    }

    private class History(val sessions: List<SourceRecord>) : HealthSource {
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) = ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) =
            RecordsPage(sessions.filter { val t = Instant.parse(it.wire.startTime); t >= start && t < end }, null)
        override suspend fun earliest(kind: RecordKind): Instant? = sessions.minOfOrNull { Instant.parse(it.wire.startTime) }
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
    }

    @Test
    fun `workouts sent bare are read again once when the server starts taking their detail`() = runTest {
        val source = History(listOf(SourceRecord(RecordEncoder.encode(exercise, run())!!)))
        val store = InMemorySyncStore().apply {
            save(exercise.name, TypeState(changesToken = "t", backfillDone = true, counted = true, stored = 1))
        }
        val sent = mutableListOf<Batch>()
        val now = start.plus(Duration.ofDays(1))
        val engine = SyncEngine(source, store, { sent += it; null }, { now }, ZoneOffset.UTC)
        val old = StateResponse(wantedTypes = listOf(exercise.name), capabilities = listOf("record-origin", "record-detail"))
        val new = old.copy(capabilities = old.capabilities + "workout-detail")

        // A 1.50 server: nothing read again.
        engine.run(listOf(exercise), old, now.plusSeconds(3600))
        assertTrue(sent.flatMap { it.records }.isEmpty())

        // The server takes the detail: the history goes again, once.
        engine.run(listOf(exercise), new, now.plusSeconds(3600))
        assertEquals(listOf(uuid), sent.flatMap { it.records }.map { it.id })

        sent.clear()
        engine.run(listOf(exercise), new, now.plusSeconds(3600))
        assertTrue(sent.flatMap { it.records }.isEmpty())
    }

    @Test
    fun `a type of the detail that can be read only later brings the workouts once more`() = runTest {
        val source = History(listOf(SourceRecord(RecordEncoder.encode(exercise, run())!!)))
        val done = TypeState(changesToken = "t", backfillDone = true, counted = true, stored = 1)
        val now = start.plus(Duration.ofDays(1))
        val server = StateResponse(wantedTypes = listOf(exercise.name), capabilities = listOf("workout-detail"))
        suspend fun InMemorySyncStore.sent(readable: Set<String>, kinds: List<RecordKind> = listOf(exercise)): List<String> {
            val sent = mutableListOf<Batch>()
            SyncEngine(source, this, { sent += it; null }, { now }, ZoneOffset.UTC).run(kinds, server, now.plusSeconds(3600), workoutTypes = readable)
            return sent.flatMap { it.records }.map { it.id }
        }
        val steps = setOf("StepsRecord")
        val all = steps + "ElevationGainedRecord" + "HeartRateRecord"

        // Connected before the server took the climb, so nobody was asked for it; allowed after the update.
        val store = InMemorySyncStore().apply { save(exercise.name, done) }
        assertEquals(listOf(uuid), store.sent(steps))
        assertEquals(emptyList<String>(), store.sent(steps))
        assertEquals(listOf(uuid), store.sent(steps + "ElevationGainedRecord"))
        // The group with the heart rate off, then on.
        assertEquals(listOf(uuid), store.sent(all))
        assertEquals(emptyList<String>(), store.sent(all))
        assertEquals(emptyList<String>(), store.sent(all - "HeartRateRecord"))
        assertEquals(listOf(uuid), store.sent(all))
        // The workouts themselves off and on again: nothing went out without its detail meanwhile.
        assertEquals(emptyList<String>(), store.sent(setOf("HeartRateRecord"), kinds = emptyList()))
        assertEquals(emptyList<String>(), store.sent(all))

        // Read by a version that did not keep the types: what is allowed now is taken as known.
        val older = InMemorySyncStore().apply {
            save(exercise.name, done)
            save(SyncEngine.WORKOUT_DETAIL_STATE, TypeState(backfillDone = true))
        }
        assertEquals(emptyList<String>(), older.sent(steps))
        assertEquals(listOf(uuid), older.sent(all))
    }

    @Test
    fun `a phone that never sent a workout reads nothing again`() = runTest {
        val store = InMemorySyncStore()
        val now = start.plus(Duration.ofDays(1))
        val sent = mutableListOf<Batch>()
        val state = StateResponse(wantedTypes = listOf(exercise.name), capabilities = listOf("workout-detail"))
        SyncEngine(History(emptyList()), store, { sent += it; null }, { now }, ZoneOffset.UTC)
            .run(listOf(exercise), state, now.plusSeconds(3600))
        assertTrue(store.load(SyncEngine.WORKOUT_DETAIL_STATE).backfillDone)
        assertTrue(sent.flatMap { it.records }.isEmpty())
    }
}
