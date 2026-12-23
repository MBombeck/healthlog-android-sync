package dev.healthlog.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Volume
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireSample
import dev.healthlog.sync.api.WireWorkoutTotals
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * [HealthSource] on top of the Health Connect client. [leftOut] are the types
 * the user switched off in the app; a workout goes out without them, also when
 * Health Connect would still hand them over.
 */
class HealthConnectSource(
    private val client: HealthConnectClient,
    private val leftOut: Set<KClass<out Record>> = emptySet(),
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) : HealthSource {

    override suspend fun changesToken(kind: RecordKind): String =
        client.getChangesToken(ChangesTokenRequest(recordTypes = setOf(kind.type)))

    override suspend fun changes(kind: RecordKind, token: String): ChangesPage {
        val response = client.getChanges(token)
        if (response.changesTokenExpired) {
            return ChangesPage(emptyList(), emptyList(), token, hasMore = false, expired = true)
        }
        val upserts = mutableListOf<SourceRecord>()
        val deletions = mutableListOf<String>()
        for (change in response.changes) {
            when (change) {
                is UpsertionChange -> encode(kind, change.record)?.let { upserts += it }
                is DeletionChange -> deletions += change.recordId
            }
        }
        return ChangesPage(upserts, deletions, response.nextChangesToken, response.hasMore)
    }

    override suspend fun read(kind: RecordKind, start: Instant, end: Instant, pageToken: String?): RecordsPage {
        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = kind.type,
                timeRangeFilter = TimeRangeFilter.between(start, end),
                ascendingOrder = false,
                pageSize = PAGE_SIZE,
                pageToken = pageToken,
            ),
        )
        // Older Health Connect versions return "" instead of null on the last page.
        return RecordsPage(response.records.mapNotNull { encode(kind, it) }, response.pageToken?.takeUnless { it.isEmpty() })
    }

    override suspend fun earliest(kind: RecordKind): Instant? {
        val response = client.readRecords(
            ReadRecordsRequest(
                recordType = kind.type,
                timeRangeFilter = TimeRangeFilter.before(Instant.now().plus(Duration.ofDays(1))),
                ascendingOrder = true,
                pageSize = 1,
            ),
        )
        val record = response.records.firstOrNull() ?: return null
        return RecordEncoder.startOf(record)
    }

    override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate): List<WireAggregate> {
        val (metricName, anyMetric) = dailyMetric(kind) ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val metric = anyMetric as AggregateMetric<Any>
        val computedAt = Instant.now().iso()
        val groups = client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = setOf(metric),
                timeRangeFilter = TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1),
            ),
        )
        // Days without data come back empty and are left out, so a total the
        // server holds is never overwritten with zero by a gap. The engine
        // clears a day itself where a change emptied it (SyncEngine.dayTotals).
        return groups.mapNotNull { g ->
            val value = g.result[metric] ?: return@mapNotNull null
            WireAggregate.dayTotal(metricName, g.startTime.toLocalDate(), toNumber(value), computedAt)
        }
    }

    override suspend fun hourlyHeartRate(start: Instant, end: Instant): List<WireAggregate> {
        val groups = client.aggregateGroupByDuration(
            AggregateGroupByDurationRequest(
                metrics = setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX),
                timeRangeFilter = TimeRangeFilter.between(start, end),
                timeRangeSlicer = Duration.ofHours(1),
            ),
        )
        return groups.mapNotNull { g ->
            val avg = g.result[HeartRateRecord.BPM_AVG]?.toDouble() ?: return@mapNotNull null
            WireAggregate.hourlyHeartRate(
                local = g.startTime.atOffset(g.zoneOffset).toLocalDateTime(),
                zoneOffsetSeconds = g.zoneOffset.totalSeconds,
                avg = avg,
                min = g.result[HeartRateRecord.BPM_MIN]?.toDouble() ?: avg,
                max = g.result[HeartRateRecord.BPM_MAX]?.toDouble() ?: avg,
            )
        }
    }

    override suspend fun workoutDetail(session: SourceRecord): SourceRecord {
        val w = session.wire
        val start = w.startTime?.let(Instant::parse) ?: return session
        val end = w.endTime?.let(Instant::parse) ?: return session
        if (!end.isAfter(start)) return session
        val range = TimeRangeFilter.between(start, end)
        // One request per type: a type the user did not allow fails alone.
        suspend fun <T : Any> sum(type: KClass<out Record>, vararg metrics: AggregateMetric<T>): Map<AggregateMetric<T>, T> {
            if (type in leftOut) return emptyMap()
            return try {
                val result = client.aggregate(AggregateRequest(metrics.toSet(), range))
                metrics.mapNotNull { m -> result[m]?.let { m to it } }.toMap()
            } catch (e: SecurityException) {
                emptyMap()
            }
        }
        val energy = sum(ActiveCaloriesBurnedRecord::class, ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL).values.firstOrNull()
        val distance = sum(DistanceRecord::class, DistanceRecord.DISTANCE_TOTAL).values.firstOrNull()
        val steps = sum(StepsRecord::class, StepsRecord.COUNT_TOTAL).values.firstOrNull()
        val elevation = sum(ElevationGainedRecord::class, ElevationGainedRecord.ELEVATION_GAINED_TOTAL).values.firstOrNull()
        val heart = sum(HeartRateRecord::class, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MAX)
        val totals = (w.totals ?: WireWorkoutTotals()).copy(
            energyKcal = energy?.inKilocalories,
            distanceM = distance?.inMeters,
            steps = steps,
            elevationM = elevation?.inMeters,
            heartRateMin = heart[HeartRateRecord.BPM_MIN]?.toDouble(),
            heartRateAvg = heart[HeartRateRecord.BPM_AVG]?.toDouble(),
            heartRateMax = heart[HeartRateRecord.BPM_MAX]?.toDouble(),
        )
        val curve = try {
            if (HeartRateRecord::class in leftOut) emptyList() else heartRateCurve(range, start, end)
        } catch (e: SecurityException) {
            emptyList()
        }
        val samples = RecordEncoder.thin(curve, RecordEncoder.MAX_WORKOUT_POINTS)
        return session.copy(
            wire = w.copy(totals = totals.takeUnless { it == WireWorkoutTotals() }, samples = samples.takeIf { it.isNotEmpty() }),
            samples = session.samples + samples.size,
        )
    }

    /** Every heart-rate sample inside the session, in time order. */
    private suspend fun heartRateCurve(range: TimeRangeFilter, start: Instant, end: Instant): List<WireSample> {
        val out = mutableListOf<WireSample>()
        var pageToken: String? = null
        do {
            val page = client.readRecords(ReadRecordsRequest(HeartRateRecord::class, range, pageSize = PAGE_SIZE, pageToken = pageToken))
            page.records.forEach { r ->
                r.samples.filter { !it.time.isBefore(start) && it.time.isBefore(end) }
                    .forEach { out += WireSample(it.time.toString(), it.beatsPerMinute.toDouble()) }
            }
            pageToken = page.pageToken?.takeUnless { it.isEmpty() }
        } while (pageToken != null)
        return out.sortedBy { it.time }.distinctBy { it.time }
    }

    private fun encode(kind: RecordKind, record: Record) =
        RecordEncoder.encode(kind, record)?.let {
            SourceRecord(it, RecordEncoder.sampleCount(record), RecordEncoder.routeWithheld(record))
        }

    companion object {
        const val PAGE_SIZE = 500

        /** The server's day-total metrics. */
        fun dailyMetric(kind: RecordKind): Pair<String, AggregateMetric<*>>? = when (kind.type) {
            StepsRecord::class -> WireAggregate.STEPS to StepsRecord.COUNT_TOTAL
            ActiveCaloriesBurnedRecord::class -> WireAggregate.ACTIVE_CALORIES to ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL
            DistanceRecord::class -> WireAggregate.DISTANCE to DistanceRecord.DISTANCE_TOTAL
            FloorsClimbedRecord::class -> WireAggregate.FLOORS to FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL
            HydrationRecord::class -> WireAggregate.HYDRATION to HydrationRecord.VOLUME_TOTAL
            // Health Connect integrates the basal metabolic rate over the day.
            BasalMetabolicRateRecord::class -> WireAggregate.BASAL_CALORIES to BasalMetabolicRateRecord.BASAL_CALORIES_TOTAL
            WheelchairPushesRecord::class -> WireAggregate.WHEELCHAIR_PUSHES to WheelchairPushesRecord.COUNT_TOTAL
            else -> null
        }

        /** The server's units: steps, floors and pushes as a count, energy in small calories, distance in metres, hydration in litres. */
        fun toNumber(value: Any): Double = when (value) {
            is Energy -> value.inCalories
            is Length -> value.inMeters
            is Volume -> value.inLiters
            is Number -> value.toDouble()
            else -> error("unexpected aggregate value $value")
        }
    }
}
