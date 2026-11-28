package dev.healthlog.sync.health

import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.aggregate.AggregateMetric
import androidx.health.connect.client.changes.DeletionChange
import androidx.health.connect.client.changes.UpsertionChange
import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.request.AggregateGroupByDurationRequest
import androidx.health.connect.client.request.AggregateGroupByPeriodRequest
import androidx.health.connect.client.request.ChangesTokenRequest
import androidx.health.connect.client.request.ReadRecordsRequest
import androidx.health.connect.client.time.TimeRangeFilter
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import dev.healthlog.sync.api.WireAggregate
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.Period
import java.time.ZoneId

/** [HealthSource] on top of the Health Connect client. */
class HealthConnectSource(
    private val client: HealthConnectClient,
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
                is UpsertionChange -> upserts += encode(kind, change.record)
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
        return RecordsPage(response.records.map { encode(kind, it) }, response.pageToken?.takeUnless { it.isEmpty() })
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
        val wire = RecordEncoder.encode(kind, record)
        return Instant.parse(wire.time ?: wire.startTime ?: return null)
    }

    override suspend fun dailyTotals(kind: RecordKind, from: LocalDate, to: LocalDate): List<WireAggregate> {
        val (metricName, anyMetric) = dailyMetric(kind) ?: return emptyList()
        @Suppress("UNCHECKED_CAST")
        val metric = anyMetric as AggregateMetric<Any>
        val z = zone()
        val groups = client.aggregateGroupByPeriod(
            AggregateGroupByPeriodRequest(
                metrics = setOf(metric),
                timeRangeFilter = TimeRangeFilter.between(from.atStartOfDay(), to.plusDays(1).atStartOfDay()),
                timeRangeSlicer = Period.ofDays(1),
            ),
        )
        // Days without data come back empty and are left out, so a total the
        // server holds is never overwritten with zero by a gap.
        return groups.mapNotNull { g ->
            val value = g.result[metric] ?: return@mapNotNull null
            WireAggregate(
                metric = metricName,
                date = g.startTime.toLocalDate().toString(),
                value = toNumber(value),
                zoneOffsetSeconds = z.rules.getOffset(g.startTime).totalSeconds,
            )
        }
    }

    override suspend fun hourlyHeartRate(start: Instant, end: Instant): List<WireAggregate> {
        val groups = client.aggregateGroupByDuration(
            AggregateGroupByDurationRequest(
                metrics = setOf(HeartRateRecord.BPM_AVG, HeartRateRecord.BPM_MIN, HeartRateRecord.BPM_MAX, HeartRateRecord.MEASUREMENTS_COUNT),
                timeRangeFilter = TimeRangeFilter.between(start, end),
                timeRangeSlicer = Duration.ofHours(1),
            ),
        )
        return groups.mapNotNull { g ->
            val avg = g.result[HeartRateRecord.BPM_AVG] ?: return@mapNotNull null
            val local = g.startTime.atOffset(g.zoneOffset)
            WireAggregate(
                metric = "heart_rate_mean",
                date = local.toLocalDate().toString(),
                hour = local.hour,
                value = avg.toDouble(),
                min = g.result[HeartRateRecord.BPM_MIN]?.toDouble(),
                max = g.result[HeartRateRecord.BPM_MAX]?.toDouble(),
                count = g.result[HeartRateRecord.MEASUREMENTS_COUNT],
                zoneOffsetSeconds = g.zoneOffset.totalSeconds,
            )
        }
    }

    private fun encode(kind: RecordKind, record: androidx.health.connect.client.records.Record) =
        SourceRecord(RecordEncoder.encode(kind, record), RecordEncoder.sampleCount(record))

    companion object {
        const val PAGE_SIZE = 500

        /** ASSUMPTION: metric names, chosen after the export's columns. */
        fun dailyMetric(kind: RecordKind): Pair<String, AggregateMetric<*>>? = when (kind.type) {
            StepsRecord::class -> "steps" to StepsRecord.COUNT_TOTAL
            ActiveCaloriesBurnedRecord::class -> "active_calories" to ActiveCaloriesBurnedRecord.ACTIVE_CALORIES_TOTAL
            TotalCaloriesBurnedRecord::class -> "total_calories" to TotalCaloriesBurnedRecord.ENERGY_TOTAL
            DistanceRecord::class -> "distance" to DistanceRecord.DISTANCE_TOTAL
            FloorsClimbedRecord::class -> "floors" to FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL
            else -> null
        }

        /** Same units as the record fields: count, small calories, metres, floors. */
        fun toNumber(value: Any): Double = when (value) {
            is Energy -> value.inCalories
            is Length -> value.inMeters
            is Number -> value.toDouble()
            else -> error("unexpected aggregate value $value")
        }
    }
}
