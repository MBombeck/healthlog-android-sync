package dev.healthlog.sync

import dev.healthlog.sync.api.ApiException
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.Phase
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
import dev.healthlog.sync.sync.Compression
import dev.healthlog.sync.sync.InMemorySyncStore
import dev.healthlog.sync.sync.SyncEngine
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import java.util.zip.GZIPInputStream

/** Oxygen saturation folded to hours before the server's raw boundary, and gzip bodies. */
class OxygenGzipTest {
    private val now = Instant.parse("2026-12-08T12:00:00Z")
    private val oxygen = RecordKinds.byName("OxygenSaturationRecord")!!
    private val boundary = Instant.parse("2026-09-09T00:00:00Z")

    private fun reading(id: String, at: String, pct: Double, pkg: String = "com.example") = SourceRecord(
        WireRecord(
            id = id, type = "OxygenSaturationRecord", dataOrigin = pkg, time = at, zoneOffsetSeconds = 3600,
            fields = buildJsonObject { put("percentage", pct) },
        ),
    )

    private class Readings(val all: List<SourceRecord>) : HealthSource {
        override suspend fun changesToken(kind: RecordKind) = "t"
        override suspend fun changes(kind: RecordKind, token: String) = ChangesPage(emptyList(), emptyList(), token, hasMore = false)
        override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage {
            val inWindow = all.filter { val t = Instant.parse(it.wire.time); t >= start && t < end }
            val offset = pageToken?.toInt() ?: 0
            val page = inWindow.drop(offset).take(2)
            return RecordsPage(page, if (offset + 2 < inWindow.size) (offset + 2).toString() else null)
        }
        override suspend fun earliest(kind: RecordKind): Instant? = all.minOfOrNull { Instant.parse(it.wire.time) }
        override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate) = emptyList<WireAggregate>()
        override suspend fun hourlyHeartRate(start: Instant, end: Instant) = emptyList<WireAggregate>()
    }

    private val history = listOf(
        // 06:00-07:00 local (+01:00) on 1 August: three readings, one from a skipped app.
        reading("a", "2026-08-01T05:05:00Z", 95.0),
        reading("b", "2026-08-01T05:40:00Z", 97.0),
        reading("c", "2026-08-01T05:50:00Z", 80.0, pkg = "com.skipped"),
        reading("d", "2026-08-01T06:10:00Z", 99.0),
        // After the boundary: stays a record.
        reading("e", "2026-12-01T05:00:00Z", 96.0),
    )

    private suspend fun sent(server: StateResponse): List<Batch> {
        val batches = mutableListOf<Batch>()
        SyncEngine(Readings(history), InMemorySyncStore(), { batches += it; null }, { now }, ZoneOffset.UTC)
            .run(listOf(oxygen), server, now.plus(Duration.ofDays(1)))
        return batches
    }

    @Test
    fun `before the boundary a 1_51 server gets hourly means, after it the readings`() = runTest {
        val server = StateResponse(
            wantedTypes = listOf(oxygen.name),
            wantedAggregates = listOf(WireAggregate.OXYGEN_SATURATION),
            rawDenseFrom = boundary.toString(),
            skipPackages = listOf("com.skipped"),
        )
        val batches = sent(server)
        val hours = batches.flatMap { it.aggregates }.sortedBy { it.hour }
        assertEquals(listOf("2026-08-01T06", "2026-08-01T07"), hours.map { it.hour })
        val first = hours[0]
        assertEquals(WireAggregate.OXYGEN_SATURATION, first.metric)
        assertEquals(3600, first.zoneOffsetSeconds)
        assertEquals(96.0, first.avg!!, 1e-9)
        assertEquals(95.0, first.min!!, 0.0)
        assertEquals(97.0, first.max!!, 0.0)
        assertEquals(listOf("e"), batches.flatMap { it.records }.map { it.id })
    }

    @Test
    fun `a 1_50 server gets every reading, as before`() = runTest {
        val server = StateResponse(wantedTypes = listOf(oxygen.name), rawHeartRateFrom = boundary.toString())
        val batches = sent(server)
        assertTrue(batches.all { it.aggregates.isEmpty() })
        assertEquals(setOf("a", "b", "c", "d", "e"), batches.flatMap { it.records }.map { it.id }.toSet())
    }

    @Test
    fun `a boundary without the metric listed sends readings`() {
        assertNull(StateResponse(rawDenseFrom = boundary.toString()).hourlyOxygenBefore)
    }

    @Test
    fun `a compressed batch that something on the way spoils goes once more as it is, and so do the rest`() = runTest {
        for (code in listOf(400, 415)) {
            val asked = mutableListOf<Boolean>()
            val compression = Compression(on = true)
            repeat(3) { compression.send { gzip -> asked += gzip; if (gzip) throw ApiException.Failed(code, null) } }
            assertEquals(listOf(true, false, false, false), asked)
        }
    }

    @Test
    fun `a refusal that is about the batch itself leaves the others compressed`() = runTest {
        val asked = mutableListOf<Boolean>()
        val compression = Compression(on = true)
        suspend fun refused(code: Int) = runCatching { compression.send { gzip -> asked += gzip; throw ApiException.Failed(code, null) } }.isFailure
        assertTrue(refused(422))
        assertEquals(listOf(true), asked)
        assertTrue(refused(400))
        compression.send { asked += it }
        assertEquals(listOf(true, true, false, true), asked)

        asked.clear()
        Compression(on = false).send { asked += it }
        assertEquals(listOf(false), asked)
    }

    @Test
    fun `a gzip batch carries the same JSON and the same idempotency key`() = runTest {
        val web = MockWebServer().apply { start() }
        try {
            repeat(2) { web.enqueue(MockResponse().setBody("""{"data":{"accepted":0,"results":[]},"error":null}""")) }
            val request = BatchRequest(phase = Phase.LIVE)
            val api = HealthLogApi()
            api.batch(web.url("/"), "t", request, gzip = false)
            api.batch(web.url("/"), "t", request, gzip = true)
            val plain = web.takeRequest()
            val packed = web.takeRequest()
            assertNull(plain.getHeader("Content-Encoding"))
            assertEquals("gzip", packed.getHeader("Content-Encoding"))
            val json = GZIPInputStream(packed.body.inputStream()).readBytes().toString(Charsets.UTF_8)
            assertEquals(plain.body.readUtf8(), json)
            assertEquals(plain.getHeader("Idempotency-Key"), packed.getHeader("Idempotency-Key"))
        } finally {
            web.shutdown()
        }
    }
}
