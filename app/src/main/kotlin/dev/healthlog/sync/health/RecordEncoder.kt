package dev.healthlog.sync.health

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.BasalBodyTemperatureRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyFatRecord
import androidx.health.connect.client.records.BodyTemperatureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.CervicalMucusRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseRouteResult
import androidx.health.connect.client.records.ExerciseSegment
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.HeartRateVariabilityRmssdRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.HydrationRecord
import androidx.health.connect.client.records.IntermenstrualBleedingRecord
import androidx.health.connect.client.records.LeanBodyMassRecord
import androidx.health.connect.client.records.MenstruationFlowRecord
import androidx.health.connect.client.records.MenstruationPeriodRecord
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.OvulationTestRecord
import androidx.health.connect.client.records.OxygenSaturationRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SexualActivityRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.units.Mass
import dev.healthlog.sync.api.WireDelta
import dev.healthlog.sync.api.WireDevice
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.api.WireRoutePoint
import dev.healthlog.sync.api.WireSample
import dev.healthlog.sync.api.WireStage
import dev.healthlog.sync.api.WireWorkoutTotals
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.time.Duration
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
 * a span. The server turns both into cycle days. A meal is a span with its
 * name, meal type and nutrients (`energy` in small calories, every mass in
 * grams); a mindfulness session is a span and nothing else. The cycle
 * details are instants with the code or value Health Connect has; the server
 * puts each on the day's cycle log. A skin-temperature session is a span with
 * its deltas in °C; a height an instant in metres.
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
        "BodyWaterMassRecord", "BoneMassRecord", "MindfulnessSessionRecord", "NutritionRecord",
        // 1.51: the cycle details, skin temperature and height.
        "IntermenstrualBleedingRecord", "BasalBodyTemperatureRecord", "OvulationTestRecord",
        "CervicalMucusRecord", "SexualActivityRecord", "SkinTemperatureRecord", "HeightRecord",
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
            recordingMethod = m.recordingMethod.takeIf { it != 0 },
        )
        return when (record) {
            is WeightRecord -> base.spot(record.time, record.zoneOffset) { put("weight", record.weight.inGrams) }
            is BodyFatRecord -> base.spot(record.time, record.zoneOffset) { put("percentage", record.percentage.value) }
            is LeanBodyMassRecord -> base.spot(record.time, record.zoneOffset) { put("mass", record.mass.inGrams) }
            is BodyWaterMassRecord -> base.spot(record.time, record.zoneOffset) { put("body_water_mass", record.mass.inGrams) }
            is BoneMassRecord -> base.spot(record.time, record.zoneOffset) { put("mass", record.mass.inGrams) }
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
                .copy(
                    stages = record.stages.map { WireStage(it.startTime.iso(), it.endTime.iso(), it.stage) },
                    title = text(record.title, MAX_TITLE),
                    notes = text(record.notes, MAX_NOTES),
                )
            is ExerciseSessionRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(
                    exerciseType = record.exerciseType,
                    title = text(record.title, MAX_TITLE),
                    notes = text(record.notes, MAX_NOTES),
                    totals = pauseSeconds(record)?.let { WireWorkoutTotals(pauseSec = it) },
                    route = route(record),
                )
            is MenstruationFlowRecord -> base.copy(
                time = record.time.iso(),
                zoneOffsetSeconds = record.zoneOffset?.totalSeconds,
                flow = record.flow,
            )
            is MenstruationPeriodRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is MindfulnessSessionRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(title = text(record.title, MAX_TITLE), notes = text(record.notes, MAX_NOTES))
            is NutritionRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset).copy(
                name = record.name?.trim()?.take(MAX_NAME)?.takeIf { it.isNotEmpty() },
                mealType = record.mealType,
                fields = buildJsonObject { nutrients(record) },
            )
            is IntermenstrualBleedingRecord -> base.instant(record.time, record.zoneOffset)
            is BasalBodyTemperatureRecord -> base.instant(record.time, record.zoneOffset)
                .copy(temperature = record.temperature.inCelsius)
            is OvulationTestRecord -> base.instant(record.time, record.zoneOffset).copy(result = record.result)
            is CervicalMucusRecord -> base.instant(record.time, record.zoneOffset).copy(appearance = record.appearance)
            is SexualActivityRecord -> base.instant(record.time, record.zoneOffset).copy(protectionUsed = record.protectionUsed)
            is HeightRecord -> base.instant(record.time, record.zoneOffset).copy(height = record.height.inMeters)
            is SkinTemperatureRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
                .copy(deltas = record.deltas.take(MAX_DELTAS).map { WireDelta(it.time.iso(), it.delta.inCelsius) })
            // Summed types never go out as records, only as day totals; their
            // times tell the engine which days a change touched.
            is StepsRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is ActiveCaloriesBurnedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is DistanceRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is TotalCaloriesBurnedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is FloorsClimbedRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is HydrationRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is WheelchairPushesRecord -> base.span(record.startTime, record.startZoneOffset, record.endTime, record.endZoneOffset)
            is BasalMetabolicRateRecord -> base.instant(record.time, record.zoneOffset)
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

    /**
     * The nutrients a meal has, under the export's column names. Only what the
     * record carries; a nutrient nobody entered is left out, not sent as 0.
     */
    private fun JsonObjectBuilder.nutrients(r: NutritionRecord) {
        r.energy?.let { put("energy", it.inCalories) }
        r.energyFromFat?.let { put("energy_from_fat", it.inCalories) }
        val masses: List<Pair<String, Mass?>> = listOf(
            "protein" to r.protein,
            "total_carbohydrate" to r.totalCarbohydrate,
            "total_fat" to r.totalFat,
            "saturated_fat" to r.saturatedFat,
            "monounsaturated_fat" to r.monounsaturatedFat,
            "polyunsaturated_fat" to r.polyunsaturatedFat,
            "trans_fat" to r.transFat,
            "unsaturated_fat" to r.unsaturatedFat,
            "sugar" to r.sugar,
            "dietary_fiber" to r.dietaryFiber,
            "cholesterol" to r.cholesterol,
            "sodium" to r.sodium,
            "potassium" to r.potassium,
            "caffeine" to r.caffeine,
            "calcium" to r.calcium,
            "iron" to r.iron,
            "magnesium" to r.magnesium,
            "phosphorus" to r.phosphorus,
            "zinc" to r.zinc,
            "copper" to r.copper,
            "manganese" to r.manganese,
            "selenium" to r.selenium,
            "chromium" to r.chromium,
            "molybdenum" to r.molybdenum,
            "iodine" to r.iodine,
            "vitamin_a" to r.vitaminA,
            "vitamin_b6" to r.vitaminB6,
            "vitamin_b12" to r.vitaminB12,
            "vitamin_c" to r.vitaminC,
            "vitamin_d" to r.vitaminD,
            "vitamin_e" to r.vitaminE,
            "vitamin_k" to r.vitaminK,
            "thiamin" to r.thiamin,
            "riboflavin" to r.riboflavin,
            "niacin" to r.niacin,
            "pantothenic_acid" to r.pantothenicAcid,
            "biotin" to r.biotin,
            "folate" to r.folate,
            "folic_acid" to r.folicAcid,
            "chloride" to r.chloride,
        )
        for ((name, mass) in masses) mass?.let { put(name, it.inGrams) }
    }

    /** The server's caps on a device's maker or model and on a meal's name. */
    private const val MAX_DEVICE_TEXT = 64
    private const val MAX_NAME = 400

    /** The server's caps on a session's title and note. */
    private const val MAX_TITLE = 400
    private const val MAX_NOTES = 4000

    /** Free text trimmed and capped; null when empty. */
    internal fun text(s: String?, max: Int): String? {
        val t = s?.trim() ?: return null
        // Cut where the server counts (UTF-16 units), never through a surrogate pair.
        val cut = if (t.length <= max) t else t.take(max).let { if (it.last().isHighSurrogate()) it.dropLast(1) else it }
        return cut.takeIf { it.isNotEmpty() }
    }

    /** The server's cap on a skin-temperature session's deltas. */
    private const val MAX_DELTAS = 5_000

    private fun WireRecord.spot(time: Instant, offset: ZoneOffset?, fields: JsonObjectBuilder.() -> Unit) =
        copy(time = time.iso(), zoneOffsetSeconds = offset?.totalSeconds, fields = buildJsonObject(fields))

    private fun WireRecord.instant(time: Instant, offset: ZoneOffset?) =
        copy(time = time.iso(), zoneOffsetSeconds = offset?.totalSeconds)

    private fun WireRecord.span(start: Instant, startOffset: ZoneOffset?, end: Instant, endOffset: ZoneOffset?) =
        copy(
            startTime = start.iso(),
            endTime = end.iso(),
            startZoneOffsetSeconds = startOffset?.totalSeconds,
            endZoneOffsetSeconds = endOffset?.totalSeconds,
        )

    /** Samples a record carries, for the per-batch sample limit; a session's route points count too. */
    fun sampleCount(record: Record): Int = when (record) {
        is HeartRateRecord -> record.samples.size
        is ExerciseSessionRecord -> route(record)?.size ?: 0
        else -> 0
    }

    const val EXERCISE = "ExerciseSessionRecord"

    /** Points per session the server takes for each of the heart-rate curve and the route. */
    const val MAX_WORKOUT_POINTS = 2_000

    /** Seconds the session was paused, from its pause segments; null without any. */
    internal fun pauseSeconds(record: ExerciseSessionRecord): Long? {
        val pauses = record.segments.filter { it.segmentType == ExerciseSegment.EXERCISE_SEGMENT_TYPE_PAUSE }
        if (pauses.isEmpty()) return null
        return pauses.sumOf { Duration.between(it.startTime, it.endTime).seconds.coerceAtLeast(0) }
    }

    /**
     * The session's GPS track; null when Health Connect holds none or does not
     * hand it over with this read ([routeWithheld]).
     */
    internal fun route(record: ExerciseSessionRecord): List<WireRoutePoint>? =
        (record.exerciseRouteResult as? ExerciseRouteResult.Data)?.let { route(it.exerciseRoute) }

    /**
     * Whether the session has a GPS track this read did not bring. Health
     * Connect gives a track written by another app only while this app is
     * open, and only with the user's consent; a background read never gets it,
     * whatever was allowed.
     */
    fun routeWithheld(record: Record): Boolean =
        record is ExerciseSessionRecord && record.exerciseRouteResult is ExerciseRouteResult.ConsentRequired

    /** A GPS track, thinned evenly to [MAX_WORKOUT_POINTS]; null without a point. */
    fun route(route: ExerciseRoute): List<WireRoutePoint>? {
        val points = route.route
        if (points.isEmpty()) return null
        return thin(points, MAX_WORKOUT_POINTS).map {
            WireRoutePoint(it.time.iso(), it.latitude, it.longitude, it.altitude?.inMeters)
        }
    }

    /** At most [max] of [items], evenly spread, the first and the last kept. */
    fun <T> thin(items: List<T>, max: Int): List<T> {
        if (items.size <= max) return items
        if (max < 2) return items.take(max)
        val step = (items.size - 1).toDouble() / (max - 1)
        return (0 until max).map { items[Math.round(it * step).toInt()] }
    }

    /** The time a record starts at, for finding the oldest one. */
    fun startOf(r: Record): Instant? = when (r) {
        is WeightRecord -> r.time
        is BodyFatRecord -> r.time
        is LeanBodyMassRecord -> r.time
        is BodyWaterMassRecord -> r.time
        is BoneMassRecord -> r.time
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
        is MindfulnessSessionRecord -> r.startTime
        is NutritionRecord -> r.startTime
        is HydrationRecord -> r.startTime
        is StepsRecord -> r.startTime
        is ActiveCaloriesBurnedRecord -> r.startTime
        is DistanceRecord -> r.startTime
        is TotalCaloriesBurnedRecord -> r.startTime
        is FloorsClimbedRecord -> r.startTime
        is WheelchairPushesRecord -> r.startTime
        is BasalMetabolicRateRecord -> r.time
        is IntermenstrualBleedingRecord -> r.time
        is BasalBodyTemperatureRecord -> r.time
        is OvulationTestRecord -> r.time
        is CervicalMucusRecord -> r.time
        is SexualActivityRecord -> r.time
        is HeightRecord -> r.time
        is SkinTemperatureRecord -> r.startTime
        else -> null
    }
}


internal fun Instant.iso(): String = toString()
