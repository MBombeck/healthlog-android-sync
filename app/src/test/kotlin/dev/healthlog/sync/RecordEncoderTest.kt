package dev.healthlog.sync

import androidx.health.connect.client.records.BloodGlucoseRecord
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.BodyWaterMassRecord
import androidx.health.connect.client.records.BoneMassRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.FloorsClimbedRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.MealType
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.BloodGlucose
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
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
import dev.healthlog.sync.health.HealthConnectSource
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

/** The server refuses unknown keys, so every shape is held to the keys its schema has, written down here by hand. */
class RecordEncoderTest {
    private val t = Instant.parse("2026-11-28T06:40:00Z")
    private val plusOne = ZoneOffset.ofHours(1)
    private val uuid = "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c"
    private fun kind(name: String) = RecordKinds.byName(name)!!

    private val common = setOf("id", "type", "package", "deviceType", "device", "lastModified", "recordingMethod")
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
    fun `body water and bone mass are spot readings in grams`() {
        val water = BodyWaterMassRecord(time = t, zoneOffset = plusOne, mass = Mass.kilograms(41.2), metadata = Metadata.manualEntryWithId(uuid))
        val w = json(RecordEncoder.encode(kind("BodyWaterMassRecord"), water)!!)
        assertTrue(w.keys.toString(), w.keys.all { it in spotKeys })
        assertEquals("BodyWaterMassRecord", w["type"]!!.jsonPrimitive.content)
        assertEquals(setOf("body_water_mass"), w["fields"]!!.jsonObject.keys)
        assertEquals(41_200.0, w["fields"]!!.jsonObject["body_water_mass"]!!.jsonPrimitive.double, 0.001)
        assertEquals(t, RecordEncoder.startOf(water))

        val bone = BoneMassRecord(time = t, zoneOffset = plusOne, mass = Mass.kilograms(3.1), metadata = Metadata.manualEntryWithId(uuid))
        val b = json(RecordEncoder.encode(kind("BoneMassRecord"), bone)!!)
        assertTrue(b.keys.toString(), b.keys.all { it in spotKeys })
        assertEquals(setOf("mass"), b["fields"]!!.jsonObject.keys)
        assertEquals(3_100.0, b["fields"]!!.jsonObject["mass"]!!.jsonPrimitive.double, 0.001)
        assertEquals(t, RecordEncoder.startOf(bone))
    }

    @Test
    fun `a mindfulness session is a span with its title and note`() {
        val session = MindfulnessSessionRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(600), endZoneOffset = plusOne,
            metadata = Metadata.manualEntryWithId(uuid),
            mindfulnessSessionType = MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MEDITATION,
            title = "Evening", notes = "private",
        )
        val o = json(RecordEncoder.encode(kind("MindfulnessSessionRecord"), session)!!)
        assertEquals(spanKeys - setOf("package", "deviceType", "device") + setOf("title", "notes"), o.keys - setOf("package"))
        assertEquals("Evening", o["title"]!!.jsonPrimitive.content)
        assertEquals("private", o["notes"]!!.jsonPrimitive.content)
        assertEquals("2026-11-28T06:50:00Z", o["end"]!!.jsonPrimitive.content)
        assertEquals(t, RecordEncoder.startOf(session))
        assertTrue(kind("MindfulnessSessionRecord").feature != null)
    }

    @Test
    fun `a meal is a span with name, meal type and only the nutrients it has`() {
        val meal = NutritionRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(900), endZoneOffset = plusOne,
            metadata = Metadata.manualEntryWithId(uuid),
            name = "  Porridge with berries ",
            mealType = MealType.MEAL_TYPE_BREAKFAST,
            energy = Energy.kilocalories(420.0),
            protein = Mass.grams(14.0),
            totalCarbohydrate = Mass.grams(62.5),
            totalFat = Mass.grams(9.0),
            sodium = Mass.milligrams(120.0),
            vitaminC = Mass.milligrams(30.0),
        )
        val o = json(RecordEncoder.encode(kind("NutritionRecord"), meal)!!)

        assertEquals(spanKeys - setOf("package", "deviceType", "device") + setOf("name", "mealType", "fields"), o.keys - setOf("package"))
        assertEquals("Porridge with berries", o["name"]!!.jsonPrimitive.content)
        assertEquals(MealType.MEAL_TYPE_BREAKFAST, o["mealType"]!!.jsonPrimitive.int)
        val f = o["fields"]!!.jsonObject
        assertEquals(setOf("energy", "protein", "total_carbohydrate", "total_fat", "sodium", "vitamin_c"), f.keys)
        // Small calories and grams, as the export has them.
        assertEquals(420_000.0, f["energy"]!!.jsonPrimitive.double, 0.001)
        assertEquals(62.5, f["total_carbohydrate"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(0.12, f["sodium"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(0.03, f["vitamin_c"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(t, RecordEncoder.startOf(meal))
    }

    @Test
    fun `a meal with every nutrient stays inside the server's field limit and its name inside 400 characters`() {
        val g = Mass.grams(1.0)
        val meal = NutritionRecord(
            startTime = t, startZoneOffset = null, endTime = t.plusSeconds(60), endZoneOffset = null,
            metadata = Metadata.manualEntryWithId(uuid),
            name = "n".repeat(1000),
            energy = Energy.kilocalories(1.0), energyFromFat = Energy.kilocalories(1.0),
            biotin = g, caffeine = g, calcium = g, chloride = g, cholesterol = g, chromium = g, copper = g,
            dietaryFiber = g, folate = g, folicAcid = g, iodine = g, iron = g, magnesium = g, manganese = g,
            molybdenum = g, monounsaturatedFat = g, niacin = g, pantothenicAcid = g, phosphorus = g,
            polyunsaturatedFat = g, potassium = g, protein = g, riboflavin = g, saturatedFat = g, selenium = g,
            sodium = g, sugar = g, thiamin = g, totalCarbohydrate = g, totalFat = g, transFat = g,
            unsaturatedFat = g, vitaminA = g, vitaminB12 = g, vitaminB6 = g, vitaminC = g, vitaminD = g,
            vitaminE = g, vitaminK = g, zinc = g,
        )
        val wire = RecordEncoder.encode(kind("NutritionRecord"), meal)!!
        val expected = setOf(
            "energy", "protein", "total_carbohydrate", "total_fat", "saturated_fat", "monounsaturated_fat",
            "polyunsaturated_fat", "trans_fat", "unsaturated_fat", "sugar", "dietary_fiber", "cholesterol", "sodium",
            "potassium", "caffeine", "calcium", "iron", "magnesium", "phosphorus", "zinc", "copper", "manganese",
            "selenium", "chromium", "molybdenum", "iodine", "vitamin_a", "vitamin_b6", "vitamin_b12", "vitamin_c",
            "vitamin_d", "vitamin_e", "vitamin_k", "thiamin", "riboflavin", "niacin", "pantothenic_acid", "biotin",
            "folate", "energy_from_fat", "folic_acid", "chloride",
        )
        assertEquals(expected, wire.fields!!.keys)
        assertTrue(wire.fields!!.size <= 64)
        assertEquals(400, wire.name!!.length)
        assertNull(wire.mealType?.takeIf { it != MealType.MEAL_TYPE_UNKNOWN })
    }

    @Test
    fun `floors climbed are a day total, never a record`() {
        val floors = kind("FloorsClimbedRecord")
        assertTrue(floors.summed)
        val (name, metric) = HealthConnectSource.dailyMetric(floors)!!
        assertEquals("FLOORS_CLIMBED_TOTAL", name)
        assertEquals(FloorsClimbedRecord.FLOORS_CLIMBED_TOTAL, metric)
        assertEquals(12.0, HealthConnectSource.toNumber(12.0), 0.0)
        assertFalse(RecordEncoder.supports(floors))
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
        val climb = ElevationGainedRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(600), endZoneOffset = plusOne,
            elevation = Length.meters(42.0), metadata = Metadata.manualEntryWithId(uuid),
        )
        assertNull(RecordEncoder.encode(kind("ElevationGainedRecord"), climb))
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
            wantedTypes = listOf("WeightRecord", "ElevationGainedRecord"),
            wantedAggregates = listOf(WireAggregate.STEPS),
        )
        assertTrue(RecordKinds.wanted(kind("WeightRecord"), state))
        assertTrue(RecordKinds.wanted(kind("StepsRecord"), state))
        // Listed, but the app has no shape for it yet.
        assertFalse(RecordKinds.wanted(kind("ElevationGainedRecord"), state))
        // A day total the server doesn't list.
        assertFalse(RecordKinds.wanted(kind("HydrationRecord"), state))
        assertFalse(RecordKinds.wanted(kind("DistanceRecord"), state))
        assertFalse(RecordKinds.wanted(kind("FloorsClimbedRecord"), state))
        assertFalse(RecordKinds.wanted(kind("BloodPressureRecord"), state))
        // Types the app can encode but this server doesn't list yet.
        listOf("BodyWaterMassRecord", "BoneMassRecord", "MindfulnessSessionRecord", "NutritionRecord")
            .forEach { assertFalse(it, RecordKinds.wanted(kind(it), state)) }
    }

    private val newTypes = listOf("BodyWaterMassRecord", "BoneMassRecord", "MindfulnessSessionRecord", "NutritionRecord")
    private val serverWithNewTypes = StateResponse(
        wantedTypes = listOf("WeightRecord") + newTypes,
        wantedAggregates = listOf(WireAggregate.STEPS, WireAggregate.FLOORS),
    )

    @Test
    fun `the new types are read once the server lists them`() {
        val names = RecordKinds.select(RecordKinds.permissions(RecordKinds.all), serverWithNewTypes).kinds.map { it.name }
        assertEquals((newTypes + listOf("FloorsClimbedRecord", "StepsRecord", "WeightRecord")).sorted(), names.sorted())
    }

    @Test
    fun `a new type the user has not allowed is left out and named once, the rest syncs`() {
        val denied = listOf("NutritionRecord", "BoneMassRecord", "FloorsClimbedRecord").map { kind(it).readPermission }.toSet()
        val s = RecordKinds.select(RecordKinds.permissions(RecordKinds.all) - denied, serverWithNewTypes)
        val names = s.kinds.map { it.name }

        assertEquals(listOf("BodyWaterMassRecord", "MindfulnessSessionRecord", "StepsRecord", "WeightRecord"), names.sorted())
        assertEquals(setOf("NutritionRecord", "BoneMassRecord", "FloorsClimbedRecord"), s.missing)
        // The notice goes out for types not named before, and never twice.
        assertEquals(s.missing, SyncError.untold(s.missing, told = emptySet()))
        assertTrue(SyncError.untold(s.missing, told = s.missing).isEmpty())
    }

    @Test
    fun `a phone without mindfulness neither reads it nor counts it as missing`() {
        val s = RecordKinds.select(emptySet(), serverWithNewTypes) { it.feature == null }
        assertFalse("MindfulnessSessionRecord" in s.missing)
        assertTrue("NutritionRecord" in s.missing)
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
        assertTrue(RecordKinds.permissions(RecordKinds.all).contains(RecordKinds.BACKGROUND))
        RecordEncoder.SUPPORTED.forEach { assertTrue(it, RecordKinds.byName(it) != null) }
    }
}
