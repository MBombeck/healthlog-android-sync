package dev.healthlog.sync

import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.IntermenstrualBleedingRecord
import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Pressure
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.Phase
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireDevice
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneOffset

/** Every shape here is checked against the server's strict schema (no unknown keys). */
class RecordEncoderTest {
    private val t = Instant.parse("2026-11-28T06:40:00Z")
    private val plusOne = ZoneOffset.ofHours(1)
    private val uuid = "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c"
    private fun kind(name: String) = RecordKinds.byName(name)!!

    private val common = setOf("id", "type", "package", "deviceType", "device", "lastModified")
    private val spotKeys = common + setOf("time", "zoneOffsetSeconds", "fields")
    private val spanKeys = common + setOf("start", "end", "startZoneOffsetSeconds", "endZoneOffsetSeconds")

    private fun json(r: WireRecord): JsonObject =
        WireJson.encodeToJsonElement(WireRecord.serializer(), r).jsonObject

    @Test
    fun `weight is a spot reading in grams with the documented keys only`() {
        val record = WeightRecord(
            time = t,
            zoneOffset = plusOne,
            weight = Mass.kilograms(82.35),
            metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_SCALE, manufacturer = "Withings", model = "Body+")),
        )
        val o = json(RecordEncoder.encode(kind("WeightRecord"), record)!!)

        assertTrue(o.keys.toString(), o.keys.all { it in spotKeys })
        assertEquals("WeightRecord", o["type"]!!.jsonPrimitive.content)
        assertEquals(uuid, o["id"]!!.jsonPrimitive.content)
        assertEquals("2026-11-28T06:40:00Z", o["time"]!!.jsonPrimitive.content)
        assertEquals(3600, o["zoneOffsetSeconds"]!!.jsonPrimitive.int)
        assertEquals(Device.TYPE_SCALE, o["deviceType"]!!.jsonPrimitive.int)
        assertEquals(82_350.0, o["fields"]!!.jsonObject["weight"]!!.jsonPrimitive.double, 0.001)
        // Where it came from: the scale's maker and model next to its class.
        assertEquals(setOf("manufacturer", "model"), o["device"]!!.jsonObject.keys)
        assertEquals("Withings", o["device"]!!.jsonObject["manufacturer"]!!.jsonPrimitive.content)
        assertEquals("Body+", o["device"]!!.jsonObject["model"]!!.jsonPrimitive.content)
    }

    @Test
    fun `maker and model are trimmed, capped and left out when Health Connect has neither`() {
        fun device(d: Device?) = RecordEncoder.encode(
            kind("WeightRecord"),
            WeightRecord(
                time = t, zoneOffset = plusOne, weight = Mass.kilograms(80.0),
                metadata = if (d == null) Metadata.manualEntryWithId(uuid) else Metadata.autoRecordedWithId(uuid, d),
            ),
        )!!

        assertNull(device(null).device)
        // A device class alone is no origin; the class already goes out as deviceType.
        assertNull(device(Device(type = Device.TYPE_WATCH)).device)
        assertNull(device(Device(type = Device.TYPE_WATCH, manufacturer = "  ", model = "")).device)
        assertEquals(WireDevice(model = "Galaxy Watch6"), device(Device(type = Device.TYPE_WATCH, manufacturer = " ", model = " Galaxy Watch6 ")).device)
        val long = device(Device(type = Device.TYPE_WATCH, manufacturer = "m".repeat(200), model = "x".repeat(65))).device!!
        assertEquals(64, long.manufacturer!!.length)
        assertEquals(64, long.model!!.length)
        // Only the model: the other key is left out, not sent as null.
        val o = json(device(Device(type = Device.TYPE_WATCH, model = "Galaxy Watch6")))
        assertEquals(setOf("model"), o["device"]!!.jsonObject.keys)
    }

    @Test
    fun `blood pressure carries systolic and diastolic in mmHg`() {
        val record = BloodPressureRecord(
            time = t,
            zoneOffset = plusOne,
            systolic = Pressure.millimetersOfMercury(128.0),
            diastolic = Pressure.millimetersOfMercury(82.0),
            bodyPosition = BloodPressureRecord.BODY_POSITION_SITTING_DOWN,
            measurementLocation = BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_UPPER_ARM,
            metadata = Metadata.manualEntryWithId(uuid),
        )
        val f = RecordEncoder.encode(kind("BloodPressureRecord"), record)!!.fields!!
        assertEquals(128.0, f["systolic"]!!.jsonPrimitive.double, 0.0)
        assertEquals(82.0, f["diastolic"]!!.jsonPrimitive.double, 0.0)
        assertEquals(BloodPressureRecord.BODY_POSITION_SITTING_DOWN, f["body_position"]!!.jsonPrimitive.int)
    }

    @Test
    fun `glucose goes in mmol per litre with its relation to the meal`() {
        val record = BloodGlucoseRecord(
            time = t,
            zoneOffset = plusOne,
            level = BloodGlucose.millimolesPerLiter(5.4),
            specimenSource = BloodGlucoseRecord.SPECIMEN_SOURCE_CAPILLARY_BLOOD,
            mealType = MealType.MEAL_TYPE_BREAKFAST,
            relationToMeal = BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL,
            metadata = Metadata.manualEntryWithId(uuid),
        )
        val f = RecordEncoder.encode(kind("BloodGlucoseRecord"), record)!!.fields!!
        assertEquals(5.4, f["level"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(BloodGlucoseRecord.RELATION_TO_MEAL_BEFORE_MEAL, f["relation_to_meal"]!!.jsonPrimitive.int)
        // The server allows at most 16 fields, numbers or short strings only.
        assertTrue(f.size <= 16)
    }

    @Test
    fun `heart rate is a series with samples in bpm`() {
        val record = HeartRateRecord(
            startTime = t,
            startZoneOffset = plusOne,
            endTime = t.plusSeconds(120),
            endZoneOffset = plusOne,
            samples = listOf(
                HeartRateRecord.Sample(t, 61),
                HeartRateRecord.Sample(t.plusSeconds(60), 64),
                HeartRateRecord.Sample(t.plusSeconds(120), 66),
            ),
            metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_WATCH)),
        )
        val o = json(RecordEncoder.encode(kind("HeartRateRecord"), record)!!)

        assertTrue(o.keys.toString(), o.keys.all { it in spanKeys + "samples" })
        // A watch without maker or model: no device object at all.
        assertFalse("device" in o)
        assertEquals("2026-11-28T06:40:00Z", o["start"]!!.jsonPrimitive.content)
        assertEquals("2026-11-28T06:42:00Z", o["end"]!!.jsonPrimitive.content)
        val samples = o["samples"]!!.jsonArray
        assertEquals(3, samples.size)
        assertEquals(setOf("time", "bpm"), samples[1].jsonObject.keys)
        assertEquals(64.0, samples[1].jsonObject["bpm"]!!.jsonPrimitive.double, 0.0)
        assertEquals(3, RecordEncoder.sampleCount(record))
    }

    @Test
    fun `sleep carries its stages, exercise its type`() {
        val start = Instant.parse("2026-11-27T22:31:00Z")
        val sleep = SleepSessionRecord(
            startTime = start,
            startZoneOffset = plusOne,
            endTime = start.plusSeconds(3600),
            endZoneOffset = plusOne,
            stages = listOf(
                SleepSessionRecord.Stage(start, start.plusSeconds(1800), SleepSessionRecord.STAGE_TYPE_LIGHT),
                SleepSessionRecord.Stage(start.plusSeconds(1800), start.plusSeconds(3600), SleepSessionRecord.STAGE_TYPE_DEEP),
            ),
            metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_RING)),
        )
        val s = json(RecordEncoder.encode(kind("SleepSessionRecord"), sleep)!!)
        assertTrue(s.keys.all { it in spanKeys + "stages" })
        val deep = s["stages"]!!.jsonArray[1].jsonObject
        assertEquals(setOf("start", "end", "stage"), deep.keys)
        assertEquals(SleepSessionRecord.STAGE_TYPE_DEEP, deep["stage"]!!.jsonPrimitive.int)

        val run = ExerciseSessionRecord(
            startTime = start,
            startZoneOffset = plusOne,
            endTime = start.plusSeconds(1800),
            endZoneOffset = plusOne,
            exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
            metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_WATCH)),
        )
        val e = json(RecordEncoder.encode(kind("ExerciseSessionRecord"), run)!!)
        assertTrue(e.keys.all { it in spanKeys + "exerciseType" })
        assertEquals(ExerciseSessionRecord.EXERCISE_TYPE_RUNNING, e["exerciseType"]!!.jsonPrimitive.int)
    }

    @Test
    fun `a type the server doesn't take is not encoded`() {
        val bleeding = IntermenstrualBleedingRecord(time = t, zoneOffset = plusOne, metadata = Metadata.manualEntryWithId(uuid))
        assertNull(RecordEncoder.encode(kind("IntermenstrualBleedingRecord"), bleeding))
    }

    @Test
    fun `steps keep their times for the engine but never go out as records`() {
        val record = StepsRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(900), endZoneOffset = plusOne,
            count = 1200, metadata = Metadata.unknownRecordingMethodWithId(uuid),
        )
        val wire = RecordEncoder.encode(kind("StepsRecord"), record)!!
        assertEquals("2026-11-28T06:40:00Z", wire.startTime)
        assertNull(wire.fields)
        assertTrue(kind("StepsRecord").summed)
    }

    @Test
    fun `aggregates have the server's two shapes`() {
        val day = WireJson.encodeToJsonElement(
            WireAggregate.serializer(),
            WireAggregate.dayTotal(WireAggregate.STEPS, LocalDate.parse("2026-11-29"), 9123.0, "2026-11-30T06:00:00Z"),
        ).jsonObject
        assertEquals(setOf("metric", "day", "value", "computedAt"), day.keys)

        val hour = WireJson.encodeToJsonElement(
            WireAggregate.serializer(),
            WireAggregate.hourlyHeartRate(LocalDateTime.parse("2026-03-01T07:00"), 3600, 64.0, 51.0, 92.0),
        ).jsonObject
        assertEquals(setOf("metric", "hour", "zoneOffsetSeconds", "avg", "min", "max"), hour.keys)
        assertEquals("2026-03-01T07", hour["hour"]!!.jsonPrimitive.content)
        assertEquals("HEART_RATE_BPM", hour["metric"]!!.jsonPrimitive.content)
    }

    @Test
    fun `batch envelope has the phase and a stable idempotency key`() {
        val record = RecordEncoder.encode(
            kind("WeightRecord"),
            WeightRecord(time = t, zoneOffset = plusOne, weight = Mass.kilograms(80.0), metadata = Metadata.manualEntryWithId(uuid)),
        )!!
        val request = BatchRequest(phase = Phase.BACKFILL, records = listOf(record), deletes = listOf(uuid))
        val body = HealthLogApi.encodeBatch(request)
        val o = WireJson.parseToJsonElement(body).jsonObject

        assertEquals(setOf("phase", "records", "aggregates", "deletes"), o.keys)
        assertEquals("backfill", o["phase"]!!.jsonPrimitive.content)
        assertFalse("start" in o["records"]!!.jsonArray[0].jsonObject)
        assertEquals(HealthLogApi.idempotencyKey(body), HealthLogApi.idempotencyKey(HealthLogApi.encodeBatch(request)))
    }

    @Test
    fun `only what the server lists is read`() {
        val state = StateResponse(
            wantedTypes = listOf("WeightRecord", "IntermenstrualBleedingRecord"),
            wantedAggregates = listOf(WireAggregate.STEPS),
        )
        assertTrue(RecordKinds.wanted(kind("WeightRecord"), state))
        assertTrue(RecordKinds.wanted(kind("StepsRecord"), state))
        // Listed, but the app has no shape for it yet.
        assertFalse(RecordKinds.wanted(kind("IntermenstrualBleedingRecord"), state))
        // A day total the server doesn't list.
        assertFalse(RecordKinds.wanted(kind("HydrationRecord"), state))
        assertFalse(RecordKinds.wanted(kind("DistanceRecord"), state))
        assertFalse(RecordKinds.wanted(kind("FloorsClimbedRecord"), state))
        assertFalse(RecordKinds.wanted(kind("BloodPressureRecord"), state))
    }

    @Test
    fun `the state's capabilities decide whether records may carry their device`() {
        assertFalse(StateResponse().takesOrigin)
        val state = WireJson.decodeFromString(
            StateResponse.serializer(),
            """{"wantedTypes":["WeightRecord"],"capabilities":["record-origin","something-newer"]}""",
        )
        assertTrue(state.takesOrigin)
        assertFalse(StateResponse(capabilities = listOf("something-else")).takesOrigin)
    }

    @Test
    fun `every type has a unique name and a read permission`() {
        val names = RecordKinds.all.map { it.name }
        assertEquals(names.size, names.toSet().size)
        RecordKinds.all.forEach { assertTrue(it.readPermission.startsWith("android.permission.health.READ_")) }
        assertTrue(RecordKinds.permissions().contains(RecordKinds.BACKGROUND))
        RecordEncoder.SUPPORTED.forEach { assertTrue(it, RecordKinds.byName(it) != null) }
    }
}
