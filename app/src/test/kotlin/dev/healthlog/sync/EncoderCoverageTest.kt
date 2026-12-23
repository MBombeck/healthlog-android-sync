package dev.healthlog.sync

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
import androidx.health.connect.client.records.Vo2MaxRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Percentage
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Pressure
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.Volume
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import kotlinx.serialization.json.double
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

/**
 * One record of every type the app sends. A type the encoder has no case for
 * would be left out without an error, and one whose start it does not know
 * would count as read to the end.
 */
class EncoderCoverageTest {
    private val t = Instant.parse("2026-11-28T06:40:00Z")
    private val end = t.plusSeconds(600)
    private val utc = ZoneOffset.UTC
    private val m = Metadata.manualEntryWithId("5c1d2e3f-4a5b-4c6d-8e7f-9a0b1c2d3e4f")

    private val oneOfEach: Map<String, Record> = mapOf(
        "WeightRecord" to WeightRecord(time = t, zoneOffset = utc, weight = Mass.kilograms(80.0), metadata = m),
        "BodyFatRecord" to BodyFatRecord(time = t, zoneOffset = utc, percentage = Percentage(21.5), metadata = m),
        "LeanBodyMassRecord" to LeanBodyMassRecord(time = t, zoneOffset = utc, mass = Mass.kilograms(58.2), metadata = m),
        "BodyWaterMassRecord" to BodyWaterMassRecord(time = t, zoneOffset = utc, mass = Mass.kilograms(41.2), metadata = m),
        "BoneMassRecord" to BoneMassRecord(time = t, zoneOffset = utc, mass = Mass.kilograms(3.1), metadata = m),
        "BloodPressureRecord" to BloodPressureRecord(
            time = t, zoneOffset = utc, metadata = m,
            systolic = Pressure.millimetersOfMercury(121.0), diastolic = Pressure.millimetersOfMercury(79.0),
        ),
        "RestingHeartRateRecord" to RestingHeartRateRecord(time = t, zoneOffset = utc, beatsPerMinute = 54, metadata = m),
        "HeartRateVariabilityRmssdRecord" to
            HeartRateVariabilityRmssdRecord(time = t, zoneOffset = utc, heartRateVariabilityMillis = 42.5, metadata = m),
        "OxygenSaturationRecord" to OxygenSaturationRecord(time = t, zoneOffset = utc, percentage = Percentage(97.0), metadata = m),
        "RespiratoryRateRecord" to RespiratoryRateRecord(time = t, zoneOffset = utc, rate = 14.5, metadata = m),
        "BloodGlucoseRecord" to BloodGlucoseRecord(time = t, zoneOffset = utc, level = BloodGlucose.millimolesPerLiter(5.4), metadata = m),
        "BodyTemperatureRecord" to BodyTemperatureRecord(time = t, zoneOffset = utc, temperature = Temperature.celsius(36.7), metadata = m),
        "Vo2MaxRecord" to Vo2MaxRecord(
            time = t, zoneOffset = utc, metadata = m, vo2MillilitersPerMinuteKilogram = 44.5,
            measurementMethod = Vo2MaxRecord.MEASUREMENT_METHOD_OTHER,
        ),
        "HeartRateRecord" to HeartRateRecord(
            startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m,
            samples = listOf(HeartRateRecord.Sample(t, 61)),
        ),
        "SleepSessionRecord" to SleepSessionRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m),
        "ExerciseSessionRecord" to ExerciseSessionRecord(
            startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m,
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
        ),
        "MindfulnessSessionRecord" to MindfulnessSessionRecord(
            startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m,
            mindfulnessSessionType = MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MEDITATION,
        ),
        "NutritionRecord" to NutritionRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m),
        "MenstruationFlowRecord" to
            MenstruationFlowRecord(time = t, zoneOffset = utc, flow = MenstruationFlowRecord.FLOW_LIGHT, metadata = m),
        "MenstruationPeriodRecord" to
            MenstruationPeriodRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m),
        "IntermenstrualBleedingRecord" to IntermenstrualBleedingRecord(t, utc, m),
        "BasalBodyTemperatureRecord" to
            BasalBodyTemperatureRecord(time = t, zoneOffset = utc, temperature = Temperature.celsius(36.4), metadata = m),
        "OvulationTestRecord" to OvulationTestRecord(time = t, zoneOffset = utc, result = OvulationTestRecord.RESULT_HIGH, metadata = m),
        "CervicalMucusRecord" to CervicalMucusRecord(
            time = t, zoneOffset = utc, metadata = m,
            appearance = CervicalMucusRecord.APPEARANCE_DRY, sensation = CervicalMucusRecord.SENSATION_LIGHT,
        ),
        "SexualActivityRecord" to
            SexualActivityRecord(time = t, zoneOffset = utc, protectionUsed = SexualActivityRecord.PROTECTION_USED_PROTECTED, metadata = m),
        "SkinTemperatureRecord" to SkinTemperatureRecord(
            startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, metadata = m, deltas = emptyList(),
        ),
        "HeightRecord" to HeightRecord(time = t, zoneOffset = utc, height = Length.meters(1.8), metadata = m),
        // Summed: these go out as day totals, and the engine needs only their times.
        "StepsRecord" to StepsRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, count = 900, metadata = m),
        "DistanceRecord" to
            DistanceRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, distance = Length.meters(700.0), metadata = m),
        "FloorsClimbedRecord" to
            FloorsClimbedRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, floors = 2.0, metadata = m),
        "ActiveCaloriesBurnedRecord" to ActiveCaloriesBurnedRecord(
            startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, energy = Energy.kilocalories(30.0), metadata = m,
        ),
        "HydrationRecord" to
            HydrationRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, volume = Volume.liters(0.3), metadata = m),
        "WheelchairPushesRecord" to
            WheelchairPushesRecord(startTime = t, startZoneOffset = utc, endTime = end, endZoneOffset = utc, count = 310, metadata = m),
        "BasalMetabolicRateRecord" to
            BasalMetabolicRateRecord(time = t, zoneOffset = utc, basalMetabolicRate = Power.kilocaloriesPerDay(1650.0), metadata = m),
    )

    @Test
    fun `the encoder has a case for every type that is sent, and knows when it starts`() {
        val sent = RecordKinds.all.filter { it.summed || RecordEncoder.supports(it) }
        // A new type needs its record above.
        assertEquals(sent.map { it.name }.toSet(), oneOfEach.keys)
        for (kind in sent) {
            val record = oneOfEach.getValue(kind.name)
            assertNotNull(kind.name, RecordEncoder.encode(kind, record))
            assertEquals(kind.name, t, RecordEncoder.startOf(record))
        }
    }

    /**
     * The names are the columns the server reads the value from
     * (src/lib/import/health-connect/mapper.ts there), not copied from the
     * encoder. Under another name the server would answer `no_value`, which is
     * final.
     */
    @Test
    fun `a single reading stands under the name the server reads it from`() {
        val columns = mapOf(
            "WeightRecord" to ("weight" to 80_000.0),
            "BodyFatRecord" to ("percentage" to 21.5),
            "LeanBodyMassRecord" to ("mass" to 58_200.0),
            "RestingHeartRateRecord" to ("beats_per_minute" to 54.0),
            "HeartRateVariabilityRmssdRecord" to ("heart_rate_variability_millis" to 42.5),
            "OxygenSaturationRecord" to ("percentage" to 97.0),
            "RespiratoryRateRecord" to ("rate" to 14.5),
            "BodyTemperatureRecord" to ("temperature" to 36.7),
            "Vo2MaxRecord" to ("vo2_milliliters_per_minute_kilogram" to 44.5),
            "BodyWaterMassRecord" to ("body_water_mass" to 41_200.0),
            "BoneMassRecord" to ("mass" to 3_100.0),
        )
        for ((name, column) in columns) {
            val fields = RecordEncoder.encode(RecordKinds.byName(name)!!, oneOfEach.getValue(name))!!.fields!!
            val value = fields[column.first]
            assertNotNull("$name has $fields", value)
            assertEquals(name, column.second, value!!.jsonPrimitive.double, 0.001)
        }
    }
}
