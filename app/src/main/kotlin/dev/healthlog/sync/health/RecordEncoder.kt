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
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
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
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.RespiratoryRateRecord
import androidx.health.connect.client.records.RestingHeartRateRecord
import androidx.health.connect.client.records.SexualActivityRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.TotalCaloriesBurnedRecord
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.units.Mass
import dev.healthlog.sync.api.WireRecord
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.addJsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import java.time.Instant
import java.time.ZoneOffset

/**
 * Health Connect record -> batch envelope. The app translates nothing into
 * HealthLog terms; the server's 1.42 mapper does that.
 *
 * `fields` use the column names and units of the Health Connect export
 * database, which the server's export importer already reads (#206): mass in
 * grams, energy in small calories, length in metres, volume in litres, blood
 * glucose in mmol/L, temperature in °C, percentages 0-100, enum codes as
 * Health Connect defines them. ASSUMPTION: the column names of series samples,
 * sleep stages, exercise segments and laps (child tables in the export).
 */
object RecordEncoder {

    fun encode(kind: RecordKind, record: Record): WireRecord {
        val m = record.metadata
        val base = WireRecord(
            type = kind.name,
            id = m.id,
            dataOrigin = m.dataOrigin.packageName,
            lastModifiedTime = m.lastModifiedTime.iso(),
            clientRecordId = m.clientRecordId,
            recordingMethod = m.recordingMethod,
            deviceType = m.device?.type,
            deviceManufacturer = m.device?.manufacturer,
            deviceModel = m.device?.model,
            fields = fields(record),
        )
        val t = times(record)
        return base.copy(
            time = t.time?.iso(),
            zoneOffsetSeconds = t.zoneOffset?.totalSeconds,
            startTime = t.start?.iso(),
            endTime = t.end?.iso(),
            startZoneOffsetSeconds = t.startOffset?.totalSeconds,
            endZoneOffsetSeconds = t.endOffset?.totalSeconds,
        )
    }

    private data class Times(
        val time: Instant? = null,
        val zoneOffset: ZoneOffset? = null,
        val start: Instant? = null,
        val startOffset: ZoneOffset? = null,
        val end: Instant? = null,
        val endOffset: ZoneOffset? = null,
    )

    private fun at(time: Instant, offset: ZoneOffset?) = Times(time = time, zoneOffset = offset)
    private fun span(start: Instant, startOffset: ZoneOffset?, end: Instant, endOffset: ZoneOffset?) =
        Times(start = start, startOffset = startOffset, end = end, endOffset = endOffset)

    // The SDK keeps its InstantaneousRecord and IntervalRecord interfaces
    // internal, so the times are read type by type.
    private fun times(r: Record): Times = when (r) {
        is WeightRecord -> at(r.time, r.zoneOffset)
        is BodyFatRecord -> at(r.time, r.zoneOffset)
        is LeanBodyMassRecord -> at(r.time, r.zoneOffset)
        is BoneMassRecord -> at(r.time, r.zoneOffset)
        is BodyWaterMassRecord -> at(r.time, r.zoneOffset)
        is HeightRecord -> at(r.time, r.zoneOffset)
        is BasalMetabolicRateRecord -> at(r.time, r.zoneOffset)
        is BloodPressureRecord -> at(r.time, r.zoneOffset)
        is RestingHeartRateRecord -> at(r.time, r.zoneOffset)
        is HeartRateVariabilityRmssdRecord -> at(r.time, r.zoneOffset)
        is OxygenSaturationRecord -> at(r.time, r.zoneOffset)
        is RespiratoryRateRecord -> at(r.time, r.zoneOffset)
        is BloodGlucoseRecord -> at(r.time, r.zoneOffset)
        is BodyTemperatureRecord -> at(r.time, r.zoneOffset)
        is BasalBodyTemperatureRecord -> at(r.time, r.zoneOffset)
        is Vo2MaxRecord -> at(r.time, r.zoneOffset)
        is MenstruationFlowRecord -> at(r.time, r.zoneOffset)
        is IntermenstrualBleedingRecord -> at(r.time, r.zoneOffset)
        is OvulationTestRecord -> at(r.time, r.zoneOffset)
        is CervicalMucusRecord -> at(r.time, r.zoneOffset)
        is SexualActivityRecord -> at(r.time, r.zoneOffset)
        is HeartRateRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is StepsRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is ActiveCaloriesBurnedRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is TotalCaloriesBurnedRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is DistanceRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is FloorsClimbedRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is ElevationGainedRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is WheelchairPushesRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is SpeedRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is PowerRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is StepsCadenceRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is CyclingPedalingCadenceRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is ExerciseSessionRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is SleepSessionRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is MindfulnessSessionRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is HydrationRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is NutritionRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is MenstruationPeriodRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        is SkinTemperatureRecord -> span(r.startTime, r.startZoneOffset, r.endTime, r.endZoneOffset)
        else -> Times()
    }

    /** Samples a record carries, for the per-batch sample limit. */
    fun sampleCount(record: Record): Int = when (record) {
        is HeartRateRecord -> record.samples.size
        is SpeedRecord -> record.samples.size
        is PowerRecord -> record.samples.size
        is StepsCadenceRecord -> record.samples.size
        is CyclingPedalingCadenceRecord -> record.samples.size
        is SkinTemperatureRecord -> record.deltas.size
        else -> 0
    }

    fun fields(r: Record): JsonObject = buildJsonObject {
        when (r) {
            // Body
            is WeightRecord -> put("weight", r.weight.inGrams)
            is BodyFatRecord -> put("percentage", r.percentage.value)
            is LeanBodyMassRecord -> put("mass", r.mass.inGrams)
            is BoneMassRecord -> put("mass", r.mass.inGrams)
            is BodyWaterMassRecord -> put("mass", r.mass.inGrams)
            is HeightRecord -> put("height", r.height.inMeters)
            is BasalMetabolicRateRecord -> put("basal_metabolic_rate", r.basalMetabolicRate.inWatts)

            // Vitals
            is BloodPressureRecord -> {
                put("systolic", r.systolic.inMillimetersOfMercury)
                put("diastolic", r.diastolic.inMillimetersOfMercury)
                put("body_position", r.bodyPosition)
                put("measurement_location", r.measurementLocation)
            }
            is RestingHeartRateRecord -> put("beats_per_minute", r.beatsPerMinute)
            is HeartRateVariabilityRmssdRecord -> put("heart_rate_variability_millis", r.heartRateVariabilityMillis)
            is OxygenSaturationRecord -> put("percentage", r.percentage.value)
            is RespiratoryRateRecord -> put("rate", r.rate)
            is BloodGlucoseRecord -> {
                put("level", r.level.inMillimolesPerLiter)
                put("specimen_source", r.specimenSource)
                put("meal_type", r.mealType)
                put("relation_to_meal", r.relationToMeal)
            }
            is BodyTemperatureRecord -> {
                put("temperature", r.temperature.inCelsius)
                put("measurement_location", r.measurementLocation)
            }
            is BasalBodyTemperatureRecord -> {
                put("temperature", r.temperature.inCelsius)
                put("measurement_location", r.measurementLocation)
            }
            is SkinTemperatureRecord -> {
                r.baseline?.let { put("baseline", it.inCelsius) }
                put("measurement_location", r.measurementLocation)
                putJsonArray("deltas") {
                    r.deltas.forEach { d ->
                        addJsonObject {
                            put("time", d.time.iso())
                            put("delta", d.delta.inCelsius)
                        }
                    }
                }
            }
            is Vo2MaxRecord -> {
                put("vo2_milliliters_per_minute_kilogram", r.vo2MillilitersPerMinuteKilogram)
                put("measurement_method", r.measurementMethod)
            }
            is HeartRateRecord -> putJsonArray("samples") {
                r.samples.forEach { s ->
                    addJsonObject {
                        put("time", s.time.iso())
                        put("beats_per_minute", s.beatsPerMinute)
                    }
                }
            }

            // Activity
            is StepsRecord -> put("count", r.count)
            is ActiveCaloriesBurnedRecord -> put("energy", r.energy.inCalories)
            is TotalCaloriesBurnedRecord -> put("energy", r.energy.inCalories)
            is DistanceRecord -> put("distance", r.distance.inMeters)
            is FloorsClimbedRecord -> put("floors", r.floors)
            is ElevationGainedRecord -> put("elevation", r.elevation.inMeters)
            is WheelchairPushesRecord -> put("count", r.count)
            is SpeedRecord -> putJsonArray("samples") {
                r.samples.forEach { s -> addJsonObject { put("time", s.time.iso()); put("speed", s.speed.inMetersPerSecond) } }
            }
            is PowerRecord -> putJsonArray("samples") {
                r.samples.forEach { s -> addJsonObject { put("time", s.time.iso()); put("power", s.power.inWatts) } }
            }
            is StepsCadenceRecord -> putJsonArray("samples") {
                r.samples.forEach { s -> addJsonObject { put("time", s.time.iso()); put("rate", s.rate) } }
            }
            is CyclingPedalingCadenceRecord -> putJsonArray("samples") {
                r.samples.forEach { s ->
                    addJsonObject { put("time", s.time.iso()); put("revolutions_per_minute", s.revolutionsPerMinute) }
                }
            }
            is ExerciseSessionRecord -> {
                put("exercise_type", r.exerciseType)
                put("title", r.title)
                put("notes", r.notes)
                putJsonArray("segments") {
                    r.segments.forEach { s ->
                        addJsonObject {
                            put("segment_start_time", s.startTime.iso())
                            put("segment_end_time", s.endTime.iso())
                            put("segment_type", s.segmentType)
                            put("repetitions_count", s.repetitions)
                        }
                    }
                }
                putJsonArray("laps") {
                    r.laps.forEach { l ->
                        addJsonObject {
                            put("lap_start_time", l.startTime.iso())
                            put("lap_end_time", l.endTime.iso())
                            put("length", l.length?.inMeters)
                        }
                    }
                }
            }

            // Sleep and mind
            is SleepSessionRecord -> {
                put("title", r.title)
                put("notes", r.notes)
                putJsonArray("stages") {
                    r.stages.forEach { s ->
                        addJsonObject {
                            put("stage_start_time", s.startTime.iso())
                            put("stage_end_time", s.endTime.iso())
                            put("stage_type", s.stage)
                        }
                    }
                }
            }
            is MindfulnessSessionRecord -> {
                put("mindfulness_session_type", r.mindfulnessSessionType)
                put("title", r.title)
                put("notes", r.notes)
            }

            // Nutrition
            is HydrationRecord -> put("volume", r.volume.inLiters)
            is NutritionRecord -> nutrition(r)

            // Cycle
            is MenstruationFlowRecord -> put("flow", r.flow)
            is MenstruationPeriodRecord -> Unit
            is IntermenstrualBleedingRecord -> Unit
            is OvulationTestRecord -> put("result", r.result)
            is CervicalMucusRecord -> {
                put("appearance", r.appearance)
                put("sensation", r.sensation)
            }
            is SexualActivityRecord -> put("protection_used", r.protectionUsed)
        }
    }

    private fun JsonObjectBuilder.nutrition(r: NutritionRecord) {
        put("name", r.name)
        put("meal_type", r.mealType)
        r.energy?.let { put("energy", it.inCalories) }
        r.energyFromFat?.let { put("energy_from_fat", it.inCalories) }
        val grams: List<Pair<String, Mass?>> = listOf(
            "protein" to r.protein,
            "total_carbohydrate" to r.totalCarbohydrate,
            "total_fat" to r.totalFat,
            "saturated_fat" to r.saturatedFat,
            "unsaturated_fat" to r.unsaturatedFat,
            "monounsaturated_fat" to r.monounsaturatedFat,
            "polyunsaturated_fat" to r.polyunsaturatedFat,
            "trans_fat" to r.transFat,
            "cholesterol" to r.cholesterol,
            "dietary_fiber" to r.dietaryFiber,
            "sugar" to r.sugar,
            "sodium" to r.sodium,
            "potassium" to r.potassium,
            "chloride" to r.chloride,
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
            "folate" to r.folate,
            "folic_acid" to r.folicAcid,
            "biotin" to r.biotin,
            "pantothenic_acid" to r.pantothenicAcid,
            "caffeine" to r.caffeine,
        )
        grams.forEach { (column, mass) -> mass?.let { put(column, it.inGrams) } }
    }
}

internal fun Instant.iso(): String = toString()
