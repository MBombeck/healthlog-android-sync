package dev.healthlog.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.aggregate.AggregationResult
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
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
import kotlinx.coroutines.CancellationException
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId
import kotlin.reflect.KClass

/**
 * [HealthSource] on top of the Health Connect client. [leftOut] are the types
 * the user switched off in the app or did not allow; a workout goes out
 * without them, also when Health Connect would still hand them over.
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
                pageSize = pageSize(kind),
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

    override suspend fun isEmpty(kind: RecordKind, day: LocalDate): Boolean {
        val range = TimeRangeFilter.between(day.atStartOfDay(), day.plusDays(1).atStartOfDay())
        val records = client.readRecords(ReadRecordsRequest(recordType = kind.type, timeRangeFilter = range, pageSize = 1)).records
        // Asked after the read: a permission taken back meanwhile leaves nothing to see.
        return records.isEmpty() && kind.readPermission in client.permissionController.getGrantedPermissions()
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
        val sums = workoutSums(range)
        fun <T : Any> sum(metric: AggregateMetric<T>): T? = sums.firstNotNullOfOrNull { it[metric] }
        val totals = (w.totals ?: WireWorkoutTotals()).copy(
            energyKcal = sum(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL)?.inKilocalories,
            distanceM = sum(DistanceRecord.DISTANCE_TOTAL)?.inMeters,
            steps = sum(StepsRecord.COUNT_TOTAL),
            elevationM = sum(ElevationGainedRecord.ELEVATION_GAINED_TOTAL)?.inMeters,
            heartRateMin = sum(HeartRateRecord.BPM_MIN)?.toDouble(),
            heartRateAvg = sum(HeartRateRecord.BPM_AVG)?.toDouble(),
            heartRateMax = sum(HeartRateRecord.BPM_MAX)?.toDouble(),
        )
        val curve = if (HeartRateRecord::class in leftOut) null else ifReadable { heartRateCurve(range, start, end) }
        val samples = RecordEncoder.thin(curve.orEmpty(), RecordEncoder.MAX_WORKOUT_POINTS)
        return session.copy(
            wire = w.copy(totals = totals.takeUnless { it == WireWorkoutTotals() }, samples = samples.takeIf { it.isNotEmpty() }),
            samples = session.samples + samples.size,
        )
    }

    /**
     * All sums of a workout in one request, because Health Connect meters
     * requests. It refuses the whole request over one type that is not allowed;
     * the run leaves those out ([leftOut]), so that is one taken back since,
     * and asked for one by one only that one is missing.
     */
    private suspend fun workoutSums(range: TimeRangeFilter): List<AggregationResult> {
        val metrics = WORKOUT_METRICS.filterKeys { it !in leftOut }.values
        if (metrics.isEmpty()) return emptyList()
        return ifReadable { listOf(client.aggregate(AggregateRequest(metrics.flatten().toSet(), range))) }
            ?: metrics.mapNotNull { one -> ifReadable { client.aggregate(AggregateRequest(one, range)) } }
    }

    /**
     * [read], or null when Health Connect refuses it or cannot read what is
     * there: a workout goes out without that part of its detail, not at all
     * for one broken record of another type. A spent quota or a Health Connect
     * that does not answer is passed on.
     */
    private suspend fun <T> ifReadable(read: suspend () -> T): T? = try {
        read()
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        if (HealthConnectErrors.classify(e) != null) throw e
        null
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
        private const val PAGE_SIZE = 500

        /**
         * How many records one read brings. Health Connect meters reads and not
         * records, so single readings come in large pages; a series, a session
         * or a meal weighs as much as many of them.
         */
        fun pageSize(kind: RecordKind): Int = if (kind.type in LARGE_RECORDS) PAGE_SIZE else 2_000

        private val LARGE_RECORDS: Set<KClass<out Record>> = setOf(
            HeartRateRecord::class, ExerciseSessionRecord::class, SleepSessionRecord::class,
            SkinTemperatureRecord::class, NutritionRecord::class,
        )

        private val WORKOUT_METRICS: Map<KClass<out Record>, Set<AggregateMetric<*>>> = mapOf(
            ActiveCaloriesBurnedRecord::class to setOf(ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL),
            DistanceRecord::class to setOf(DistanceRecord.DISTANCE_TOTAL),
            StepsRecord::class to setOf(StepsRecord.COUNT_TOTAL),
            ElevationGainedRecord::class to setOf(ElevationGainedRecord.ELEVATION_GAINED_TOTAL),
            HeartRateRecord::class to setOf(HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MAX),
        )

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
