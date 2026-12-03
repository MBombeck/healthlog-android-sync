package dev.healthlog.sync.health

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.MenstruationFlowRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import dev.healthlog.sync.api.WireDevice
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireSample
import dev.healthlog.sync.api.WireStage
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.ZoneOffset

/**
 * Health Connect record to batch record. The app translates nothing into
 * HealthLog terms; the server runs its export mapper on what arrives.
 *
 * Spot readings carry `fields` under the Health Connect export's column names
 * and units: `weight` and `mass` in grams, `percentage` 0-100,
 * `systolic`/`diastolic` mmHg, `level` mmol/L with `relation_to_meal`,
 * `temperature` °C. Heart rate, sleep and exercise have their own shapes.
 * A menstruation flow record is an instant with `flow` as Health Connect
 * codes it (0 unknown, 1 light, 2 medium, 3 heavy); a menstruation period is
 * a span. The server turns both into cycle days.
 *
 * Every record carries where it came from: the writing app's package, the
 * device class, and the device's maker and model when Health Connect has them.
 *
 * Only the record types the server takes are encoded ([SUPPORTED]); a type
 * the server lists later needs its shape here first.
 */
object RecordEncoder {

    val SUPPORTED = setOf(
        "WeightRecord", "BodyFatRecord", "LeanBodyMassRecord", "BloodPressureRecord",
        "RestingHeartRateRecord", "HeartRateVariabilityRmssdRecord", "OxygenSaturationRecord",
        "RespiratoryRateRecord", "BloodGlucoseRecord", "BodyTemperatureRecord", "Vo2MaxRecord",
        "HeartRateRecord", "SleepSessionRecord", "ExerciseSessionRecord",
        "MenstruationFlowRecord", "MenstruationPeriodRecord",
    )

    /** Null for a record of a type the server doesn't take. */
    fun supports(kind: RecordKind) = kind.name in SUPPORTED

    fun encode(kind: RecordKind, record: Record): WireRecord? {
        val m = record.metadata
        val base = WireRecord(
            id = m.id,
            type = kind.name,
            dataOrigin = m.dataOrigin.packageName.takeIf { it.isNotEmpty() },
            deviceType = m.device?.type,
            device = origin(m.device),
            lastModified = m.lastModifiedTime.iso(),
        )
        return when (record) {
            is WeightRecord -> base.spot(record.time, record.zoneOffset) { put("weight", record.weight.inGrams) }
            is BodyFatRecord -> base.spot(record.time, record.zoneOffset) { put("percentage", record.percentage.value) }
            is LeanBodyMassRecord -> base.spot(record.time, record.zoneOffset) { put("mass", record.mass.inGrams) }
            is BloodPressureRecord -> base.spot(record.time, record.zoneOffset) {
                put("systolic", record.systolic.inMillimetersOfMercury)
                put("diastolic", record.diastolic.inMillimetersOfMercury)
                put("body_position", record.bodyPosition)
                put("measurement_location", record.measurementLocation)
            }
            is RestingHeartRateRecord -> base.spot(record.time, record.zoneOffset) { put("beats_per_minute", record.beatsPerMinute) }
            is HeartRateVariabilityRmssdRecord -> base.spot(record.time, record.zoneOffset) {
                put("heart_rate_variability_millis", record.heartRateVariabilityMillis)
            }
            is OxygenSaturationRecord -> base.spot(record.time, record.zoneOffset) { put("percentage", record.percentage.value) }
            is RespiratoryRateRecord -> base.spot(record.time, record.zoneOffset) { put("rate", record.rate) }
            is BloodGlucoseRecord -> base.spot(record.time, record.zoneOffset) {
                put("level", record.level.inMillimolesPerLiter)
                put("relation_to_meal", record.relationToMeal)
                put("specimen_source", record.specimenSource)
                put("meal_type", record.mealType)
            }
            is BodyTemperatureRecord -> base.spot(record.time, record.zoneOffset) {
                put("temperature", record.temperature.inCelsius)
                put("measurement_location", record.measurementLocation)
            }
            is Vo2MaxRecord -> base.spot(record.time, record.zoneOffset) {
                put("vo2_milliliters_per_minute_kilogram", record.vo2MillilitersPerMinuteKilogram)
                put("measurement_method", record.measurementMethod)
            }
            is HeartRateRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(samples = record.samples.map { WireSample(it.time.iso(), it.beatsPerMinute.toDouble()) })
            is SleepSessionRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(stages = record.stages.map { WireStage(it.startTime.iso(), it.endTime.iso(), it.stage) })
            is ExerciseSessionRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(exerciseType = record.exerciseType)
            is MenstruationFlowRecord -> base.copy(
                time = record.time.iso(),
                zoneOffsetSeconds = record.zoneOffset?.totalSeconds,
                flow = record.flow,
            )
            is MenstruationPeriodRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            // Summed types never go out as records, only as day totals; their
            // times tell the engine which days a change touched.
            is StepsRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is ActiveCaloriesBurnedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is DistanceRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is TotalCaloriesBurnedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is FloorsClimbedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is HydrationRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            else -> null
        }
    }

    /** Maker and model, trimmed and capped; null when Health Connect has neither. */
    private fun origin(device: Device?): WireDevice? {
        fun clean(s: String?) = s?.trim()?.take(MAX_DEVICE_TEXT)?.takeIf { it.isNotEmpty() }
        val manufacturer = clean(device?.manufacturer)
        val model = clean(device?.model)
        return if (manufacturer == null && model == null) null else WireDevice(manufacturer, model)
    }

    /** The server's cap on a device's maker or model. */
    private const val MAX_DEVICE_TEXT = 64

    private fun WireRecord.spot(time: Instant, offset: ZoneOffset?, fields: JsonObjectBuilder.() -> Unit) =
        copy(time = time.iso(), zoneOffsetSeconds = offset?.totalSeconds, fields = buildJsonObject(fields))

    private fun WireRecord.span(start: Instant, startOffset: ZoneOffset?, end: Instant, endOffset: ZoneOffset?) =
        copy(
            startTime = start.iso(),
            endTime = end.iso(),
            startZoneOffsetSeconds = startOffset?.totalSeconds,
            endZoneOffsetSeconds = endOffset?.totalSeconds,
        )

    /** Samples a record carries, for the per-batch sample limit. */
    fun sampleCount(record: Record): Int = (record as? HeartRateRecord)?.samples?.size ?: 0

    /** The time a record starts at, for finding the oldest one. */
    fun startOf(r: Record): Instant? = when (r) {
        is WeightRecord -> r.time
        is BodyFatRecord -> r.time
        is LeanBodyMassRecord -> r.time
        is BloodPressureRecord -> r.time
        is RestingHeartRateRecord -> r.time
        is HeartRateVariabilityRmssdRecord -> r.time
        is OxygenSaturationRecord -> r.time
        is RespiratoryRateRecord -> r.time
        is BloodGlucoseRecord -> r.time
        is BodyTemperatureRecord -> r.time
        is Vo2MaxRecord -> r.time
        is HeartRateRecord -> r.startTime
        is SleepSessionRecord -> r.startTime
        is ExerciseSessionRecord -> r.startTime
        is MenstruationFlowRecord -> r.time
        is MenstruationPeriodRecord -> r.startTime
        is HydrationRecord -> r.startTime
        is StepsRecord -> r.startTime
        is ActiveCaloriesBurnedRecord -> r.startTime
        is DistanceRecord -> r.startTime
        is TotalCaloriesBurnedRecord -> r.startTime
        is FloorsClimbedRecord -> r.startTime
        else -> null
    }
}


internal fun Instant.iso(): String = toString()
