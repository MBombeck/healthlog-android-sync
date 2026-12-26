package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.BatchResponse
import dev.healthlog.sync.api.ItemResult
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.ChangesPage
import dev.healthlog.sync.health.HealthSource
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.health.RecordsPage
import dev.healthlog.sync.health.SourceRecord
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.InMemorySentLedger
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.Replacing
import dev.healthlog.sync.sync.Sent
import dev.healthlog.sync.sync.SentDatabase
import dev.healthlog.sync.sync.SentLedger
import dev.healthlog.sync.sync.SyncEngine
import dev.healthlog.sync.sync.TypeState
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** What the phone says it replaces, against a server that keeps to the contract of HealthLog 1.51. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ReplacingTest {
    private val asks = StateResponse(
        wantedTypes = listOf("NutritionRecord"),
        wantedAggregates = listOf(WireAggregate.STEPS, WireAggregate.HYDRATION),
        capabilities = listOf(StateResponse.DAY_TOTAL_REPLACES, StateResponse.MEAL_REPLACES),
    )

    /** Lowers a total or a meal only for a request that names what is stored. */
    private class Server {
        val totals = mutableMapOf<String, Double>()
        val meals = mutableMapOf<String, JsonObject>()
        val got = mutableListOf<Batch>()

        /** The next requests arrive (true) or not, and get no answer either way. */
        val lose = ArrayDeque<Boolean>()
        private fun mark(meal: JsonObject) = "m" + meal.hashCode()
        private fun names(replaces: JsonElement?, what: (JsonPrimitive) -> Boolean) = when (replaces) {
            is JsonArray -> replaces.any { what(it.jsonPrimitive) }
            is JsonPrimitive -> replaces != JsonNull && what(replaces)
            else -> false
        }

        suspend fun send(b: Batch): BatchResponse? {
            got += b
            val lost = lose.removeFirstOrNull()
            if (lost == false) throw ApiException.Offline(IOException("no route"))
            val answer = BatchResponse(results = b.aggregates.mapIndexed(::total) + b.records.mapIndexed(::meal) + b.deletes.mapIndexed { i, id ->
                ItemResult("delete", i, if (meals.remove(id) != null) "deleted" else "not_found")
            })
            if (lost == true) throw ApiException.Offline(IOException("no answer"))
            return answer
        }

        private fun total(i: Int, a: WireAggregate): ItemResult {
            val key = "${a.metric}/${a.day}"
            val old = totals[key]
            val value = a.value!!
            val may = old == null || value >= old || a.replaces == null || names(a.replaces) { it.double == old }
            return when {
                !may -> ItemResult("aggregate", i, "skipped", "lower_than_stored")
                value == 0.0 && a.replaces != null -> ItemResult("aggregate", i, if (totals.remove(key) == null) "unchanged" else "updated")
                else -> ItemResult("aggregate", i, if (old == null) "inserted" else if (old == value) "unchanged" else "updated").also { totals[key] = value }
            }
        }

        private fun meal(i: Int, r: WireRecord): ItemResult {
            val old = meals[r.id]
            val new = r.fields!!
            val loses = old != null && old.any { (k, v) -> (new[k]?.jsonPrimitive?.double ?: 0.0) < v.jsonPrimitive.double }
            if (loses && r.replaces != null && !names(r.replaces) { it.content == mark(old!!) }) return ItemResult("record", i, "skipped", "would_lose_nutrients")
            meals[r.id] = new
            return ItemResult("record", i, if (old == null) "inserted" else if (old == new) "unchanged" else "updated", state = mark(new).takeIf { r.replaces != null })
        }
    }

    private val day = LocalDate.parse("2026-12-20")
    private val steps = "${WireAggregate.STEPS}/$day"
    private fun total(value: Double, on: LocalDate = day) = Batch(emptyList(), listOf(WireAggregate.dayTotal(WireAggregate.STEPS, on, value, null)), emptyList())
    private fun meal(vararg fields: Pair<String, Double>) = Batch(
        listOf(WireRecord(id = "soup", type = "NutritionRecord", name = "Soup", fields = buildJsonObject { fields.forEach { (k, v) -> put(k, v) } })), emptyList(), emptyList(),
    )

    private fun phone(server: Server, ledger: SentLedger = InMemorySentLedger(), state: StateResponse = asks, wholeFrom: LocalDate? = null) =
        Replacing(ledger, state, wholeFrom, server::send)

    private suspend fun Replacing.lost(batch: Batch) = assertTrue(runCatching { send(batch) }.exceptionOrNull() is ApiException.Offline)

    @Test
    fun `the phone that sent a total can lower it, another cannot`() = runTest {
        val server = Server()
        val mine = phone(server)
        mine.send(total(9123.0))
        assertEquals(JsonNull, server.got.last().aggregates.single().replaces)
        mine.send(total(700.0))
        assertEquals(700.0, server.totals[steps]!!, 0.0)

        val ledger = InMemorySentLedger()
        val other = phone(server, ledger)
        other.send(total(300.0))
        assertEquals(700.0, server.totals[steps]!!, 0.0)
        assertTrue("a refused total was never the phone's own", ledger.load(WireAggregate.STEPS, listOf("$day")).values.all { it == Sent() })
        other.send(total(200.0))
        assertEquals("nor does asking again help", 700.0, server.totals[steps]!!, 0.0)
        other.send(total(800.0))
        other.send(total(600.0))
        assertEquals(600.0, server.totals[steps]!!, 0.0)
    }

    @Test
    fun `without an answer both totals are named, whichever of them arrived`() = runTest {
        for (arrived in listOf(true, false)) {
            val server = Server()
            val phone = phone(server)
            phone.send(total(650.0))
            server.lose += arrived
            phone.lost(total(700.0))
            phone.send(total(600.0))
            assertEquals(listOf(650.0, 700.0), (server.got.last().aggregates.single().replaces as JsonArray).map { it.jsonPrimitive.double })
            assertEquals(600.0, server.totals[steps]!!, 0.0)
            phone.send(total(500.0))
            assertEquals("answered, one number is enough", JsonPrimitive(600.0), server.got.last().aggregates.single().replaces)
        }
    }

    @Test
    fun `never more than four are named, and the confirmed one stays`() = runTest {
        val server = Server()
        val phone = phone(server)
        phone.send(total(100.0))
        repeat(6) { server.lose += false; phone.lost(total(200.0 + it)) }
        phone.send(total(50.0))
        assertEquals(listOf(100.0, 203.0, 204.0, 205.0), (server.got.last().aggregates.single().replaces as JsonArray).map { it.jsonPrimitive.double })
        assertEquals(50.0, server.totals[steps]!!, 0.0)
    }

    @Test
    fun `a day that may be half hidden is never lowered`() = runTest {
        val server = Server()
        val ledger = InMemorySentLedger()
        phone(server, ledger).send(total(9000.0))
        phone(server, ledger, wholeFrom = day.plusDays(1)).send(total(12.0))
        assertEquals(JsonNull, server.got.last().aggregates.single().replaces)
        assertEquals(9000.0, server.totals[steps]!!, 0.0)
    }

    @Test
    fun `an older server hears nothing of it, but its totals are remembered`() = runTest {
        val server = Server()
        val ledger = InMemorySentLedger()
        val old = phone(server, ledger, state = asks.copy(capabilities = emptyList()))
        old.send(total(900.0))
        old.send(meal("energy" to 520.0))
        assertTrue(server.got.all { b -> b.aggregates.all { it.replaces == null } && b.records.all { it.replaces == null } })
        phone(server, ledger).send(total(400.0))
        assertEquals(400.0, server.totals[steps]!!, 0.0)
    }

    @Test
    fun `hours and screen time name nothing`() = runTest {
        val server = mutableListOf<Batch>()
        val hour = WireAggregate(WireAggregate.HEART_RATE, hour = "2026-12-20T10", avg = 60.0)
        val screen = WireAggregate(WireAggregate.SCREEN_TIME, day = "$day", totalMinutes = 10)
        Replacing(InMemorySentLedger(), asks, null) { server += it; null }.send(Batch(emptyList(), listOf(hour, screen), emptyList()))
        assertEquals(listOf(hour, screen), server.single().aggregates)
    }

    @Test
    fun `the phone that sent a meal can take something out, another cannot`() = runTest {
        val server = Server()
        val mine = phone(server)
        mine.send(meal("energy" to 520.0, "protein" to 32.0))
        assertEquals(JsonNull, server.got.last().records.single().replaces)
        phone(server).send(meal("energy" to 520.0))
        assertEquals(setOf("energy", "protein"), server.meals["soup"]!!.keys)
        mine.send(meal("energy" to 520.0))
        assertEquals(setOf("energy"), server.meals["soup"]!!.keys)
        mine.send(meal("energy" to 400.0))
        assertEquals(400.0, server.meals["soup"]!!["energy"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun `a meal without an answer goes out once more as it was, before it changes`() = runTest {
        for (arrived in listOf(true, false)) {
            val server = Server()
            val phone = phone(server)
            server.lose += arrived
            phone.lost(meal("energy" to 520.0, "protein" to 32.0))
            phone.send(meal("energy" to 520.0))
            val (first, again, changed) = server.got.map { it.records.single() }
            assertEquals(first, again)
            assertEquals(setOf("energy"), changed.fields!!.keys)
            assertEquals("arrived $arrived", setOf("energy"), server.meals["soup"]!!.keys)
        }
    }

    @Test
    fun `the same meal again needs no extra request`() = runTest {
        val server = Server()
        val phone = phone(server)
        server.lose += true
        phone.lost(meal("energy" to 520.0))
        phone.send(meal("energy" to 520.0))
        assertEquals(2, server.got.size)
        phone.send(meal("energy" to 100.0))
        assertEquals(100.0, server.meals["soup"]!!["energy"]!!.jsonPrimitive.double, 0.0)
    }

    @Test
    fun `a meal another phone added to meanwhile keeps what was added`() = runTest {
        val server = Server()
        val phone = phone(server)
        phone.send(meal("energy" to 520.0))
        server.lose += true
        phone.lost(meal("energy" to 500.0))
        phone(server).send(meal("energy" to 520.0, "protein" to 32.0))
        phone.send(meal("energy" to 400.0))
        assertEquals(setOf("energy", "protein"), server.meals["soup"]!!.keys)
    }

    @Test
    fun `a last content the server refuses as a whole does not hold back the next`() = runTest {
        val ledger = InMemorySentLedger()
        var refuse = false
        val got = mutableListOf<Batch>()
        val phone = Replacing(ledger, asks, null) { b ->
            got += b
            if (got.size == 1) throw ApiException.Offline(IOException())
            if (refuse) { refuse = false; throw ApiException.Failed(422, null) }
            BatchResponse(results = listOf(ItemResult("record", 0, "inserted", state = "s")))
        }
        phone.lost(meal("energy" to 1.0))
        refuse = true
        phone.send(meal("energy" to 2.0))
        assertEquals(listOf(1.0, 1.0, 2.0), got.map { it.records.single().fields!!["energy"]!!.jsonPrimitive.double })
        assertEquals(Sent("s"), ledger.load("NutritionRecord", listOf("soup"))["soup"])
    }

    @Test
    fun `a deleted meal is forgotten`() = runTest {
        val server = Server()
        val ledger = InMemorySentLedger()
        val phone = phone(server, ledger)
        phone.send(meal("energy" to 520.0))
        phone.send(Batch(emptyList(), emptyList(), listOf("soup")))
        assertTrue(ledger.load("NutritionRecord", listOf("soup")).isEmpty())
    }

    @Test
    fun `on the wire it reads as the contract's examples do`() {
        fun json(b: Batch) = WireJson.encodeToString(BatchRequest.serializer(), BatchRequest(Phase.LIVE, b.records, b.aggregates))
        fun sum(replaces: JsonElement?) = json(Batch(emptyList(), listOf(total(600.0).aggregates.single().copy(replaces = replaces)), emptyList()))
        assertTrue(sum(JsonNull).contains(""""replaces":null"""))
        assertTrue(sum(JsonArray(listOf(JsonPrimitive(650.0), JsonPrimitive(700.0)))).contains(""""replaces":[650.0,700.0]"""))
        assertFalse(sum(null).contains("replaces"))
        val meal = meal("energy" to 1.0).records.single()
        assertTrue(json(Batch(listOf(meal.copy(replaces = JsonPrimitive("_xF4"))), emptyList(), emptyList())).contains(""""replaces":"_xF4""""))
    }

    @Test
    fun `the database keeps what the one in memory does, per pairing`() = runTest {
        val db = SentDatabase(RuntimeEnvironment.getApplication())
        for (ledger in listOf(InMemorySentLedger(), db.of("a"))) {
            ledger.save("k", mapOf("1" to Sent("5.0", listOf("6.0", "7.0")), "2" to Sent(null, listOf("{\"a\":\"ü\"}")), "3" to Sent("x")))
            ledger.save("k", mapOf("3" to null, "1" to Sent("8.0")))
            assertEquals(mapOf("1" to Sent("8.0"), "2" to Sent(null, listOf("{\"a\":\"ü\"}"))), ledger.load("k", listOf("1", "2", "3", "4")))
            assertTrue(ledger.load("other", listOf("1")).isEmpty())
        }
        assertTrue(db.of("b").load("k", listOf("1")).isEmpty())
        db.of("a").save("other", mapOf("1" to Sent("1")))
        db.of("a").forget("k")
        assertTrue(db.of("a").load("k", listOf("1", "2")).isEmpty())
        assertEquals(1, db.of("a").load("other", listOf("1")).size)
        db.clear()
        assertTrue(db.of("a").load("other", listOf("1")).isEmpty())
    }

    // ------------------------------------------------------------ whole runs

    private val now = Instant.parse("2026-12-22T12:00:00Z")
    private val stepsKind = RecordKinds.byName("StepsRecord")!!
    private val water = RecordKinds.byName("HydrationRecord")!!

    /** Health Connect with day totals. [hidden] days have records, but none of an app the total counts. */
    private inner class Phone : HealthSource {
        val totals = mutableMapOf<LocalDate, Double>()
        val hidden = mutableSetOf<LocalDate>()
        val changes = ArrayDeque<ChangesPage>()
        val asked = mutableListOf<LocalDate>()
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) = changes.removeFirstOrNull() ?: ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?) = RecordsPage(emptyList(), null)
        override suspend fun earliest(kind: RecordKind): Instant? = totals.keys.minOrNull()?.atStartOfDay()?.toInstant(ZoneOffset.UTC)
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) =
            totals.filterKeys { it in from..to }.map { (d, v) -> WireAggregate.dayTotal(if (kind == water) WireAggregate.HYDRATION else WireAggregate.STEPS, d, v, null) }
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
        override suspend fun isEmpty(kind: RecordKind, day: LocalDate): Boolean {
            asked += day
            return day !in totals && day !in hidden
        }

        fun deleted() = changes.addLast(ChangesPage(emptyList(), listOf("gone"), "t2", hasMore = false))
    }

    private val imported = TypeState(changesToken = "t0", lastSyncedAt = now.toEpochMilli(), backfillDone = true, backfillFloor = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli())

    private inner class Setup(val kind: RecordKind = stepsKind) {
        val phone = Phone()
        val server = Server()
        val store = InMemorySyncStore()
        val ledger = InMemorySentLedger()
        val key = "${if (kind == water) WireAggregate.HYDRATION else WireAggregate.STEPS}/$day"
        suspend fun run(state: StateResponse = asks) = server.got.size.let { before ->
            SyncEngine(phone, store, server::send, { now }, ZoneOffset.UTC, ledger = ledger).run(listOf(kind), state, now.plus(Duration.ofDays(1)))
            server.got.drop(before).flatMap { it.aggregates }
        }
    }

    @Test
    fun `a day emptied in Health Connect loses its total, steps as well as water`() = runTest {
        for (kind in listOf(stepsKind, water)) with(Setup(kind)) {
            store.save(kind.name, imported)
            phone.totals[day] = 4.0
            phone.totals[day.minusDays(1)] = 5.0
            run()
            assertEquals(4.0, server.totals[key]!!, 0.0)
            phone.totals -= day
            phone.deleted()
            val sent = run()
            assertNull(server.totals[key])
            assertEquals("only the day this phone had a total for", 1, sent.count { it.value == 0.0 })
            // Taken back, it is not taken back again.
            phone.asked.clear()
            phone.deleted()
            assertTrue(run().none { it.value == 0.0 })
            assertTrue(phone.asked.isEmpty())
            phone.totals[day] = 2.0
            phone.deleted()
            run()
            assertEquals(2.0, server.totals[key]!!, 0.0)
        }
    }

    @Test
    fun `a day that only looks empty keeps its total`() = runTest {
        with(Setup()) {
            store.save(kind.name, imported)
            phone.totals[day] = 4000.0
            run()
            phone.totals -= day
            // No change reported: nothing is asked, nothing goes out.
            assertTrue(run().isEmpty())
            // Records are there, of an app that is not on the priority list.
            phone.hidden += day
            phone.deleted()
            assertTrue(run().none { it.value == 0.0 })
            // After an expired token the history is read again, and clears nothing.
            phone.hidden.clear()
            phone.changes += ChangesPage(emptyList(), emptyList(), "t", hasMore = false, expired = true)
            phone.totals[day.minusDays(3)] = 10.0
            assertTrue(run().none { it.value == 0.0 })
            assertEquals(4000.0, server.totals[key]!!, 0.0)
        }
    }

    @Test
    fun `the last thirty days are counted once when the server first asks`() = runTest {
        with(Setup()) {
            store.save(kind.name, imported)
            generateSequence(day.minusDays(60)) { it.plusDays(1) }.takeWhile { it <= day }.forEach { phone.totals[it] = 100.0 }
            assertTrue(run(asks.copy(capabilities = emptyList())).isEmpty())
            assertEquals(28, run().size)
            assertTrue(run().isEmpty())
            // What it sent then it may correct.
            phone.totals[day] = 60.0
            phone.deleted()
            run()
            assertEquals(60.0, server.totals[key]!!, 0.0)
        }
    }

    @Test
    fun `a type the server drops is forgotten here too`() = runTest {
        with(Setup()) {
            store.save(kind.name, imported)
            phone.totals[day] = 100.0
            run()
            assertEquals(1, ledger.load(WireAggregate.STEPS, listOf("$day")).size)
            SyncEngine(phone, store, server::send, { now }, ZoneOffset.UTC, ledger = ledger)
                .run(emptyList(), asks.copy(wantedAggregates = listOf(WireAggregate.HYDRATION)), now.plus(Duration.ofDays(1)))
            assertTrue(ledger.load(WireAggregate.STEPS, listOf("$day")).isEmpty())
        }
    }
}
