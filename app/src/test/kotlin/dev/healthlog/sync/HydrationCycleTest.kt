package dev.healthlog.sync

import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.MenstruationFlowRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Volume
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.ChangesPage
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
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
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

/** Hydration as day totals, menstruation records, and a server that doesn't take them yet. */
class HydrationCycleTest {
    private val uuid = "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c"
    private val plusOne = ZoneOffset.ofHours(1)
    private val berlin = ZoneId.of("Europe/Berlin")
    private val hydration = RecordKinds.byName("HydrationRecord")!!
    private val flow = RecordKinds.byName("MenstruationFlowRecord")!!
    private val period = RecordKinds.byName("MenstruationPeriodRecord")!!
    private val weight = RecordKinds.byName("WeightRecord")!!

    private fun json(r: WireRecord) = WireJson.encodeToJsonElement(WireRecord.serializer(), r).jsonObject

    // ------------------------------------------------------------ encoding

    @Test
    fun `a flow record is an instant with the flow code and nothing else`() {
        val t = Instant.parse("2026-11-28T07:00:00Z")
        val record = MenstruationFlowRecord(
            time = t, zoneOffset = plusOne, flow = MenstruationFlowRecord.FLOW_MEDIUM,
            metadata = Metadata.manualEntryWithId(uuid, Device(type = Device.TYPE_PHONE)),
        )
        val o = json(RecordEncoder.encode(flow, record)!!)

        assertEquals(
            setOf("id", "type", "deviceType", "lastModified", "recordingMethod", "time", "zoneOffsetSeconds", "flow"),
            o.keys - setOf("package"),
        )
        assertEquals("MenstruationFlowRecord", o["type"]!!.jsonPrimitive.content)
        assertEquals("2026-11-28T07:00:00Z", o["time"]!!.jsonPrimitive.content)
        assertEquals(3600, o["zoneOffsetSeconds"]!!.jsonPrimitive.int)
        assertEquals(2, o["flow"]!!.jsonPrimitive.int)
    }

    @Test
    fun `flow codes go out as Health Connect has them, unknown as 0`() {
        val codes = listOf(
            MenstruationFlowRecord.FLOW_UNKNOWN to 0,
            MenstruationFlowRecord.FLOW_LIGHT to 1,
            MenstruationFlowRecord.FLOW_MEDIUM to 2,
            MenstruationFlowRecord.FLOW_HEAVY to 3,
        )
        for ((code, wire) in codes) {
            val r = MenstruationFlowRecord(
                time = Instant.parse("2026-11-28T07:00:00Z"), zoneOffset = null, flow = code,
                metadata = Metadata.manualEntryWithId(uuid),
            )
            val o = json(RecordEncoder.encode(flow, r)!!)
            assertEquals(wire, o["flow"]!!.jsonPrimitive.int)
            // Without an offset the server reads the day in the account's zone.
            assertNull(o["zoneOffsetSeconds"])
        }
    }

    @Test
    fun `a period is a span with its offsets`() {
        val start = Instant.parse("2026-11-20T00:00:00Z")
        val record = MenstruationPeriodRecord(
            startTime = start, startZoneOffset = plusOne,
            endTime = start.plus(Duration.ofDays(5)), endZoneOffset = plusOne,
            metadata = Metadata.manualEntryWithId(uuid),
        )
        val o = json(RecordEncoder.encode(period, record)!!)

        assertEquals(
            setOf("id", "type", "lastModified", "recordingMethod", "start", "end", "startZoneOffsetSeconds", "endZoneOffsetSeconds"),
            o.keys - setOf("package", "deviceType"),
        )
        assertEquals("2026-11-25T00:00:00Z", o["end"]!!.jsonPrimitive.content)
        assertEquals(start, RecordEncoder.startOf(record))
    }

    @Test
    fun `hydration is a day total in litres, never a record`() {
        assertTrue(hydration.summed)
        assertTrue(hydration.clearsEmptyDays)
        assertEquals(WireAggregate.HYDRATION, HealthConnectSource.dailyMetric(hydration)!!.first)
        assertEquals(1.75, HealthConnectSource.toNumber(Volume.milliliters(1750.0)), 1e-9)
        val start = Instant.parse("2026-11-28T08:00:00Z")
        val water = HydrationRecord(
            startTime = start, startZoneOffset = plusOne, endTime = start.plusSeconds(60), endZoneOffset = plusOne,
            volume = Volume.liters(0.3), metadata = Metadata.manualEntryWithId(uuid),
        )
        // Encoded only so the engine knows which day changed.
        val wire = RecordEncoder.encode(hydration, water)!!
        assertEquals("2026-11-28T08:00:00Z", wire.startTime)
        assertEquals(start, RecordEncoder.startOf(water))
    }

    // ------------------------------------------------------------ local days

    @Test
    fun `a record just before and just after local midnight lands on its own day`() {
        fun at(iso: String, offset: Int?) = WireRecord(id = uuid, type = "HydrationRecord", startTime = iso, startZoneOffsetSeconds = offset, endTime = iso, endZoneOffsetSeconds = offset)
        // 23:59:59 and 00:00:00 local at +01:00.
        assertEquals(listOf(LocalDate.parse("2026-11-28")), SyncEngine.localDays(at("2026-11-28T22:59:59Z", 3600), ZoneOffset.UTC))
        assertEquals(listOf(LocalDate.parse("2026-11-29")), SyncEngine.localDays(at("2026-11-28T23:00:00Z", 3600), ZoneOffset.UTC))
        // Without an offset the phone's zone decides.
        assertEquals(listOf(LocalDate.parse("2026-11-29")), SyncEngine.localDays(at("2026-11-28T23:30:00Z", null), berlin))
    }

    @Test
    fun `a span across midnight touches both days`() {
        val r = WireRecord(
            id = uuid, type = "HydrationRecord",
            startTime = "2026-11-28T22:50:00Z", startZoneOffsetSeconds = 3600,
            endTime = "2026-11-28T23:10:00Z", endZoneOffsetSeconds = 3600,
        )
        assertEquals(listOf(LocalDate.parse("2026-11-28"), LocalDate.parse("2026-11-29")), SyncEngine.localDays(r, ZoneOffset.UTC))
    }

    @Test
    fun `days stay right across both daylight saving switches`() {
        fun at(iso: String) = WireRecord(id = uuid, type = "MenstruationFlowRecord", time = iso)
        // Spring forward: 2026-03-29 02:00 CET becomes 03:00 CEST. 00:30Z is 01:30 local,
        // 22:30Z is 00:30 on the 30th (CEST, +2).
        assertEquals(listOf(LocalDate.parse("2026-03-29")), SyncEngine.localDays(at("2026-03-29T00:30:00Z"), berlin))
        assertEquals(listOf(LocalDate.parse("2026-03-29")), SyncEngine.localDays(at("2026-03-29T21:59:59Z"), berlin))
        assertEquals(listOf(LocalDate.parse("2026-03-30")), SyncEngine.localDays(at("2026-03-29T22:00:00Z"), berlin))
        // Fall back: 2026-10-25 03:00 CEST becomes 02:00 CET, a 25-hour day.
        assertEquals(listOf(LocalDate.parse("2026-10-25")), SyncEngine.localDays(at("2026-10-24T22:00:00Z"), berlin))
        assertEquals(listOf(LocalDate.parse("2026-10-25")), SyncEngine.localDays(at("2026-10-25T22:59:59Z"), berlin))
        assertEquals(listOf(LocalDate.parse("2026-10-26")), SyncEngine.localDays(at("2026-10-25T23:00:00Z"), berlin))
    }

    @Test
    fun `an emptied day gets a zero, a day with a total keeps it`() {
        val from = LocalDate.parse("2026-10-24")
        val to = LocalDate.parse("2026-10-26")
        val totals = listOf(WireAggregate.dayTotal(WireAggregate.HYDRATION, LocalDate.parse("2026-10-25"), 1.2, "x"))
        val out = SyncEngine.withEmptyDays(totals, WireAggregate.HYDRATION, from, to, "now")

        assertEquals(
            mapOf("2026-10-24" to 0.0, "2026-10-25" to 1.2, "2026-10-26" to 0.0),
            out.associate { it.day!! to it.value!! },
        )
        assertTrue(out.all { it.metric == WireAggregate.HYDRATION })
    }

    // ------------------------------------------------------------ engine

    /** Health Connect with hydration totals for some days, and one scripted change page. */
    private class Source(val totals: Map<LocalDate, Double>, var page: ChangesPage? = null) : HealthSource {
        val records = mutableListOf<SourceRecord>()
        override suspend fun changesToken(kind: RecordKind) = "t0"
        override suspend fun changes(kind: RecordKind, token: String): ChangesPage =
            page?.also { page = null } ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) =
            RecordsPage(records.filter { Instant.parse(it.wire.startTime ?: it.wire.time) in start..<end }, null)
        override suspend fun earliest(kind: RecordKind): Instant? = records.minOfOrNull { Instant.parse(it.wire.startTime ?: it.wire.time) }
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) =
            totals.filterKeys { it in from..to }.map { (d, v) -> WireAggregate.dayTotal(WireAggregate.HYDRATION, d, v, "hc") }
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
    }

    private val now = Instant.parse("2026-11-28T12:00:00Z")

    private suspend fun runOnce(source: Source, kind: RecordKind = hydration, store: InMemorySyncStore = InMemorySyncStore()): List<Batch> {
        val sent = mutableListOf<Batch>()
        SyncEngine(source, store, { sent += it; null }, { now }, ZoneOffset.UTC).run(listOf(kind), StateResponse(), now.plus(Duration.ofDays(1)))
        return sent
    }

    private fun water(id: String, iso: String) = SourceRecord(
        WireRecord(id = id, type = "HydrationRecord", startTime = iso, endTime = iso, startZoneOffsetSeconds = 0, endZoneOffsetSeconds = 0),
    )

    /** Water whose first import is done; this phone's history of it starts with the year. */
    private val imported = dev.healthlog.sync.sync.TypeState(
        changesToken = "t0", backfillDone = true, backfillFloor = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli(),
    )

    @Test
    fun `a changed hydration record resends its day's total`() = runTest {
        val day = LocalDate.parse("2026-11-27")
        val store = InMemorySyncStore().apply { save("HydrationRecord", dev.healthlog.sync.sync.TypeState(changesToken = "t0", backfillDone = true)) }
        val source = Source(mapOf(day to 2.1), ChangesPage(listOf(water("w", "2026-11-27T09:00:00Z")), emptyList(), "t1", hasMore = false))
        val sent = runOnce(source, store = store)

        val aggs = sent.flatMap { it.aggregates }
        assertEquals(listOf(WireAggregate.dayTotal(WireAggregate.HYDRATION, day, 2.1, "hc")), aggs)
        assertTrue(sent.all { it.records.isEmpty() })
        assertEquals("t1", store.load("HydrationRecord").changesToken)
    }

    @Test
    fun `a day whose last hydration record changed away sends 0`() = runTest {
        val store = InMemorySyncStore().apply { save("HydrationRecord", imported) }
        // The record now sits on the 27th, nothing is left there in Health Connect.
        val source = Source(emptyMap(), ChangesPage(listOf(water("w", "2026-11-27T09:00:00Z")), emptyList(), "t1", hasMore = false))
        val aggs = runOnce(source, store = store).flatMap { it.aggregates }

        assertEquals(1, aggs.size)
        assertEquals("2026-11-27", aggs[0].day)
        assertEquals(0.0, aggs[0].value!!, 0.0)
        assertEquals(now.toString(), aggs[0].computedAt)
    }

    @Test
    fun `a hydration deletion recounts the last thirty days and clears the emptied ones`() = runTest {
        val store = InMemorySyncStore().apply { save("HydrationRecord", imported) }
        val kept = LocalDate.parse("2026-11-26")
        val source = Source(mapOf(kept to 1.5), ChangesPage(emptyList(), listOf(uuid), "t1", hasMore = false))
        val sent = runOnce(source, store = store)
        val byDay = sent.flatMap { it.aggregates }.associate { it.day!! to it.value!! }

        assertEquals(30, byDay.size)
        assertEquals("2026-10-30", byDay.keys.min())
        assertEquals(1.5, byDay["2026-11-26"]!!, 0.0)
        assertTrue(byDay.filterKeys { it != "2026-11-26" }.values.all { it == 0.0 })
        // A summed type's deletion is a recount, never a record delete.
        assertTrue(sent.all { it.deletes.isEmpty() })
    }

    @Test
    fun `the history backfill sends no zeros for empty days`() = runTest {
        val day = LocalDate.parse("2026-11-20")
        val source = Source(mapOf(day to 0.8))
        source.records += water("w", "2026-11-20T10:00:00Z")
        val aggs = runOnce(source).flatMap { it.aggregates }

        assertEquals(listOf("2026-11-20"), aggs.map { it.day })
        assertEquals(0.8, aggs.single().value!!, 0.0)
    }

    @Test
    fun `a menstruation deletion goes out as a record delete`() = runTest {
        val store = InMemorySyncStore().apply { save("MenstruationFlowRecord", dev.healthlog.sync.sync.TypeState(changesToken = "t0", backfillDone = true)) }
        val source = Source(emptyMap(), ChangesPage(emptyList(), listOf(uuid), "t1", hasMore = false))
        val sent = runOnce(source, kind = flow, store = store)

        assertEquals(listOf(uuid), sent.flatMap { it.deletes })
        assertTrue(sent.all { it.aggregates.isEmpty() })
    }

    // ------------------------------------------------------------ server and permissions

    private val all = RecordKinds.permissions(RecordKinds.all)

    /** What a 1.49 server lists in its state: no hydration, no cycle. */
    private val oldServer = StateResponse(
        wantedTypes = listOf("WeightRecord", "HeartRateRecord", "SleepSessionRecord", "ExerciseSessionRecord"),
        wantedAggregates = listOf(WireAggregate.STEPS, WireAggregate.ACTIVE_CALORIES, WireAggregate.DISTANCE, WireAggregate.HEART_RATE),
    )
    private val newServer = oldServer.copy(
        wantedTypes = oldServer.wantedTypes + listOf("MenstruationFlowRecord", "MenstruationPeriodRecord"),
        wantedAggregates = oldServer.wantedAggregates + WireAggregate.HYDRATION,
    )

    @Test
    fun `an older server is never sent hydration or cycle records`() {
        val s = RecordKinds.select(all, oldServer)
        val names = s.kinds.map { it.name }
        assertFalse("HydrationRecord" in names)
        assertFalse("MenstruationFlowRecord" in names)
        assertFalse("MenstruationPeriodRecord" in names)
        assertTrue("WeightRecord" in names)
        // Nothing to tell the user either: the server doesn't want them.
        assertTrue(s.missing.isEmpty())
    }

    @Test
    fun `after the server update the new types are read`() {
        val names = RecordKinds.select(all, newServer).kinds.map { it.name }
        assertTrue(names.containsAll(listOf("HydrationRecord", "MenstruationFlowRecord", "MenstruationPeriodRecord", "WeightRecord")))
    }

    private val meals = RecordKinds.byName("NutritionRecord")!!
    private val mealsOn = newServer.copy(wantedTypes = newServer.wantedTypes + "NutritionRecord")

    private fun meal(id: String, iso: String) = SourceRecord(
        WireRecord(id = id, type = "NutritionRecord", startTime = iso, endTime = iso, startZoneOffsetSeconds = 0, endZoneOffsetSeconds = 0),
    )

    @Test
    fun `a type the server drops and lists again is read from the start of its history`() = runTest {
        val source = Source(emptyMap())
        source.records += meal("m1", "2026-01-10T12:00:00Z")
        source.records += meal("m2", "2026-11-27T12:00:00Z")
        val store = InMemorySyncStore()
        val sent = mutableListOf<Batch>()
        val far = now.plus(Duration.ofDays(1))
        val engine = SyncEngine(source, store, { sent += it; null }, { now }, ZoneOffset.UTC)
        val floor = Instant.parse("2026-01-10T00:00:00Z").toEpochMilli()

        // Listed: the whole history is read, the type is done.
        engine.run(listOf(meals), mealsOn, far)
        assertTrue(store.load("NutritionRecord").backfillDone)
        assertEquals(floor, store.load("NutritionRecord").backfillFloor)
        assertEquals(setOf("m1", "m2"), sent.flatMap { it.records }.map { it.id }.toSet())

        // The module goes off: the server leaves the type out, the phone forgets it.
        engine.run(emptyList(), newServer, far)
        assertEquals(dev.healthlog.sync.sync.TypeState(), store.load("NutritionRecord"))

        // Listed again: a fresh token and the history from its floor, not only what changed.
        sent.clear()
        engine.run(listOf(meals), mealsOn, far)
        val st = store.load("NutritionRecord")
        assertTrue(st.backfillDone)
        assertEquals(floor, st.backfillFloor)
        assertEquals("t0", st.changesToken)
        assertEquals(setOf("m1", "m2"), sent.flatMap { it.records }.map { it.id }.toSet())
    }

    @Test
    fun `an answer that lists nothing forgets nothing`() = runTest {
        val done = dev.healthlog.sync.sync.TypeState(changesToken = "t0", backfillDone = true, backfillSent = 3)
        val store = InMemorySyncStore().apply { save("NutritionRecord", done) }
        SyncEngine(Source(emptyMap()), store, { null }, { now }, ZoneOffset.UTC)
            .run(listOf(weight), StateResponse(), now.plus(Duration.ofDays(1)))
        assertEquals(done, store.load("NutritionRecord"))
    }

    @Test
    fun `a listed type keeps its progress`() = runTest {
        val done = dev.healthlog.sync.sync.TypeState(changesToken = "t0", backfillDone = true, backfillSent = 3, counted = true)
        val store = InMemorySyncStore().apply { save("NutritionRecord", done) }
        SyncEngine(Source(emptyMap()), store, { null }, { now }, ZoneOffset.UTC)
            .run(listOf(meals), mealsOn, now.plus(Duration.ofDays(1)))
        assertEquals(done.copy(lastSyncedAt = now.toEpochMilli()), store.load("NutritionRecord"))
    }

    private fun mealHistory() = Source(emptyMap()).apply {
        records += meal("m1", "2026-01-10T12:00:00Z")
        records += meal("m2", "2026-11-27T12:00:00Z")
    }

    /** Meals imported while the server answered every one `nutrients_module_off`. */
    private val refusedImport = dev.healthlog.sync.sync.TypeState(
        changesToken = "t9", backfillDone = true, backfillSent = 2, counted = true,
        skipped = mapOf("nutrients_module_off" to 2L),
    )

    @Test
    fun `meals the server turned away with the module off are read again once it takes them`() = runTest {
        val store = InMemorySyncStore().apply { save("NutritionRecord", refusedImport) }
        val sent = mutableListOf<Batch>()
        val engine = SyncEngine(mealHistory(), store, { sent += it; null }, { now }, ZoneOffset.UTC)

        engine.run(listOf(meals), mealsOn, now.plus(Duration.ofDays(1)))

        assertEquals(setOf("m1", "m2"), sent.flatMap { it.records }.map { it.id }.toSet())
        val st = store.load("NutritionRecord")
        assertTrue(st.backfillDone)
        assertEquals(0L, st.skipped["nutrients_module_off"] ?: 0L)
    }

    @Test
    fun `a history read before the app kept answers is read again once, not on every run`() = runTest {
        val old = dev.healthlog.sync.sync.TypeState(changesToken = "t9", backfillDone = true, backfillSent = 2)
        val store = InMemorySyncStore().apply { save("NutritionRecord", old) }
        val sent = mutableListOf<Batch>()
        val engine = SyncEngine(mealHistory(), store, { sent += it; null }, { now }, ZoneOffset.UTC)
        val far = now.plus(Duration.ofDays(1))

        engine.run(listOf(meals), mealsOn, far)
        assertEquals(setOf("m1", "m2"), sent.flatMap { it.records }.map { it.id }.toSet())

        sent.clear()
        engine.run(listOf(meals), mealsOn, far)
        assertTrue(sent.flatMap { it.records }.isEmpty())
    }

    @Test
    fun `a server that still turns meals away is asked again after a week, not on every run`() = runTest {
        val store = InMemorySyncStore().apply { save("NutritionRecord", refusedImport) }
        val sent = mutableListOf<Batch>()
        var clock = now
        // An older server lists meals with the module off and refuses each again.
        val refuseAll: suspend (Batch) -> dev.healthlog.sync.api.BatchResponse? = { b ->
            sent += b
            dev.healthlog.sync.api.BatchResponse(
                results = b.records.indices.map { dev.healthlog.sync.api.ItemResult(kind = "record", index = it, status = "skipped", reason = "nutrients_module_off") },
            )
        }
        val engine = SyncEngine(mealHistory(), store, refuseAll, { clock }, ZoneOffset.UTC)

        engine.run(listOf(meals), mealsOn, clock.plus(Duration.ofDays(1)))
        assertEquals(2, sent.flatMap { it.records }.size)
        assertTrue((store.load("NutritionRecord").skipped["nutrients_module_off"] ?: 0L) > 0L)

        sent.clear()
        clock = now.plus(Duration.ofDays(2))
        engine.run(listOf(meals), mealsOn, clock.plus(Duration.ofDays(1)))
        assertTrue(sent.flatMap { it.records }.isEmpty())

        clock = now.plus(Duration.ofDays(8))
        engine.run(listOf(meals), mealsOn, clock.plus(Duration.ofDays(1)))
        assertEquals(2, sent.flatMap { it.records }.size)
    }

    @Test
    fun `a counted history with no refusal is left alone`() = runTest {
        val clean = refusedImport.copy(skipped = emptyMap(), stored = 2)
        val store = InMemorySyncStore().apply { save("NutritionRecord", clean) }
        val sent = mutableListOf<Batch>()
        SyncEngine(mealHistory(), store, { sent += it; null }, { now }, ZoneOffset.UTC)
            .run(listOf(meals), mealsOn, now.plus(Duration.ofDays(1)))
        assertTrue(sent.flatMap { it.records }.isEmpty())
    }

    @Test
    fun `without the new permissions everything else syncs and the gap is reported`() {
        val granted = all - hydration.readPermission - flow.readPermission
        val s = RecordKinds.select(granted, newServer)
        val names = s.kinds.map { it.name }

        assertTrue("WeightRecord" in names)
        assertTrue("StepsRecord" in names)
        assertFalse("HydrationRecord" in names)
        // Flow and period share READ_MENSTRUATION.
        assertFalse("MenstruationPeriodRecord" in names)
        assertEquals(setOf("HydrationRecord", "MenstruationFlowRecord", "MenstruationPeriodRecord"), s.missing)
        assertEquals(weight.readPermission, RecordKinds.byName("WeightRecord")!!.readPermission)
    }

    @Test
    fun `a type the phone's Health Connect lacks is neither read nor reported missing`() {
        val s = RecordKinds.select(emptySet(), newServer) { it.name != "HydrationRecord" }
        assertFalse("HydrationRecord" in s.missing)
        assertTrue("WeightRecord" in s.missing)
    }

    @Test
    fun `a missing type is told once, a newly missing one once more`() {
        val first = setOf("HydrationRecord")
        assertEquals(first, SyncError.untold(first, told = emptySet()))
        assertTrue(SyncError.untold(first, told = first).isEmpty())
        assertEquals(
            setOf("MenstruationFlowRecord"),
            SyncError.untold(first + "MenstruationFlowRecord", told = first),
        )
        assertFalse(SyncError.SOME_NOT_ALLOWED in SyncError.needsUser)
    }
}
