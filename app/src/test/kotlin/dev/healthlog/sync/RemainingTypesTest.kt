package dev.healthlog.sync

import androidx.health.connect.client.records.BasalBodyTemperatureRecord
import androidx.health.connect.client.records.BasalMetabolicRateRecord
import androidx.health.connect.client.records.CervicalMucusRecord
import androidx.health.connect.client.records.HeightRecord
import androidx.health.connect.client.records.IntermenstrualBleedingRecord
import androidx.health.connect.client.records.MindfulnessSessionRecord
import androidx.health.connect.client.records.OvulationTestRecord
import androidx.health.connect.client.records.SexualActivityRecord
import androidx.health.connect.client.records.SkinTemperatureRecord
import androidx.health.connect.client.records.WheelchairPushesRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Temperature
import androidx.health.connect.client.units.TemperatureDelta
import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.api.WireRecord
import dev.healthlog.sync.health.HealthConnectSource
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.sync.Batch
import dev.healthlog.sync.sync.withoutDetail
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
import java.time.ZoneOffset

/**
 * The Health Connect types a 1.51 server takes beyond 1.50: the five cycle
 * details, skin temperature, height, resting energy and wheelchair pushes.
 * Every shape is held to the server's strict schema (no unknown keys), and a
 * 1.50 server is never asked for or sent any of them.
 */
class RemainingTypesTest {
    private val t = Instant.parse("2026-11-28T06:40:00Z")
    private val plusOne = ZoneOffset.ofHours(1)
    private val uuid = "5c1d2e3f-4a5b-4c6d-8e7f-9a0b1c2d3e4f"
    private fun kind(name: String) = RecordKinds.byName(name)!!

    private val common = setOf("id", "type", "package", "deviceType", "device", "lastModified", "recordingMethod")
    private val instantKeys = common + setOf("time", "zoneOffsetSeconds")
    private val spanKeys = common + setOf("start", "end", "startZoneOffsetSeconds", "endZoneOffsetSeconds")

    private fun json(r: WireRecord): JsonObject = WireJson.encodeToJsonElement(WireRecord.serializer(), r).jsonObject

    private fun encode(name: String, record: androidx.health.connect.client.records.Record): JsonObject =
        json(RecordEncoder.encode(kind(name), record)!!)

    @Test
    fun `the cycle details are instants with Health Connect's own codes`() {
        val m = Metadata.manualEntryWithId(uuid)
        val bleeding = encode("IntermenstrualBleedingRecord", IntermenstrualBleedingRecord(t, plusOne, m))
        assertTrue(bleeding.keys.toString(), bleeding.keys.all { it in instantKeys })
        assertEquals("2026-11-28T06:40:00Z", bleeding["time"]!!.jsonPrimitive.content)
        assertEquals(3600, bleeding["zoneOffsetSeconds"]!!.jsonPrimitive.int)

        val bbt = encode(
            "BasalBodyTemperatureRecord",
            BasalBodyTemperatureRecord(time = t, zoneOffset = plusOne, temperature = Temperature.celsius(36.42), metadata = m),
        )
        assertTrue(bbt.keys.toString(), bbt.keys.all { it in instantKeys + "temperature" })
        assertEquals(36.42, bbt["temperature"]!!.jsonPrimitive.double, 0.0001)

        val test = encode(
            "OvulationTestRecord",
            OvulationTestRecord(time = t, zoneOffset = plusOne, result = OvulationTestRecord.RESULT_HIGH, metadata = m),
        )
        assertTrue(test.keys.all { it in instantKeys + "result" })
        assertEquals(OvulationTestRecord.RESULT_HIGH, test["result"]!!.jsonPrimitive.int)

        val mucus = encode(
            "CervicalMucusRecord",
            CervicalMucusRecord(
                time = t, zoneOffset = plusOne, metadata = m,
                appearance = CervicalMucusRecord.APPEARANCE_EGG_WHITE,
                sensation = CervicalMucusRecord.SENSATION_LIGHT,
            ),
        )
        // The sensation has no place in the cycle log and stays on the phone.
        assertTrue(mucus.keys.toString(), mucus.keys.all { it in instantKeys + "appearance" })
        assertEquals(CervicalMucusRecord.APPEARANCE_EGG_WHITE, mucus["appearance"]!!.jsonPrimitive.int)

        val sex = encode(
            "SexualActivityRecord",
            SexualActivityRecord(time = t, zoneOffset = plusOne, protectionUsed = SexualActivityRecord.PROTECTION_USED_UNPROTECTED, metadata = m),
        )
        assertTrue(sex.keys.all { it in instantKeys + "protectionUsed" })
        assertEquals(SexualActivityRecord.PROTECTION_USED_UNPROTECTED, sex["protectionUsed"]!!.jsonPrimitive.int)
    }

    @Test
    fun `the codes match what the server maps`() {
        // The server reads 1 positive, 2 high, 3 negative; 1 to 5 dry to egg
        // white; 1 protected, 2 unprotected.
        assertEquals(1, OvulationTestRecord.RESULT_POSITIVE)
        assertEquals(2, OvulationTestRecord.RESULT_HIGH)
        assertEquals(3, OvulationTestRecord.RESULT_NEGATIVE)
        assertEquals(0, OvulationTestRecord.RESULT_INCONCLUSIVE)
        assertEquals(1, CervicalMucusRecord.APPEARANCE_DRY)
        assertEquals(5, CervicalMucusRecord.APPEARANCE_EGG_WHITE)
        assertEquals(1, SexualActivityRecord.PROTECTION_USED_PROTECTED)
        assertEquals(2, SexualActivityRecord.PROTECTION_USED_UNPROTECTED)
    }

    @Test
    fun `a skin-temperature night is a span with its deltas in degrees`() {
        val night = SkinTemperatureRecord(
            startTime = t, startZoneOffset = plusOne,
            endTime = t.plusSeconds(7 * 3600), endZoneOffset = plusOne,
            deltas = listOf(
                SkinTemperatureRecord.Delta(t.plusSeconds(3600), TemperatureDelta.celsius(0.2)),
                SkinTemperatureRecord.Delta(t.plusSeconds(7200), TemperatureDelta.celsius(-0.1)),
            ),
            baseline = Temperature.celsius(33.9),
            measurementLocation = SkinTemperatureRecord.MEASUREMENT_LOCATION_FINGER,
            metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_RING)),
        )
        val o = encode("SkinTemperatureRecord", night)
        assertTrue(o.keys.toString(), o.keys.all { it in spanKeys + "deltas" })
        val deltas = o["deltas"]!!.jsonArray
        assertEquals(2, deltas.size)
        assertEquals(setOf("time", "delta"), deltas[0].jsonObject.keys)
        assertEquals(-0.1, deltas[1].jsonObject["delta"]!!.jsonPrimitive.double, 0.0001)
    }

    @Test
    fun `a height is an instant in metres`() {
        val o = encode(
            "HeightRecord",
            HeightRecord(time = t, zoneOffset = plusOne, height = Length.meters(1.8), metadata = Metadata.manualEntryWithId(uuid)),
        )
        assertTrue(o.keys.all { it in instantKeys + "height" })
        assertEquals(1.8, o["height"]!!.jsonPrimitive.double, 0.0001)
    }

    @Test
    fun `resting energy and wheelchair pushes are day totals, never records`() {
        val bmr = kind("BasalMetabolicRateRecord")
        val pushes = kind("WheelchairPushesRecord")
        assertTrue(bmr.summed)
        assertTrue(pushes.summed)
        assertEquals(WireAggregate.BASAL_CALORIES, HealthConnectSource.dailyMetric(bmr)!!.first)
        assertEquals(WireAggregate.WHEELCHAIR_PUSHES, HealthConnectSource.dailyMetric(pushes)!!.first)
        assertEquals(1_612_400.0, HealthConnectSource.toNumber(Energy.kilocalories(1612.4)), 0.01)
        assertEquals(2140.0, HealthConnectSource.toNumber(2140L), 0.0)

        // Their times tell the engine which days a change touched.
        val rate = RecordEncoder.encode(
            bmr,
            BasalMetabolicRateRecord(time = t, zoneOffset = plusOne, basalMetabolicRate = Power.kilocaloriesPerDay(1650.0), metadata = Metadata.manualEntryWithId(uuid)),
        )!!
        assertEquals("2026-11-28T06:40:00Z", rate.time)
        assertNull(rate.fields)
        val push = RecordEncoder.encode(
            pushes,
            WheelchairPushesRecord(
                startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(900), endZoneOffset = plusOne,
                count = 310, metadata = Metadata.autoRecordedWithId(uuid, Device(type = Device.TYPE_WATCH)),
            ),
        )!!
        assertEquals("2026-11-28T06:40:00Z", push.startTime)
        assertEquals(t, RecordEncoder.startOf(BasalMetabolicRateRecord(time = t, zoneOffset = plusOne, basalMetabolicRate = Power.watts(80.0), metadata = Metadata.manualEntryWithId(uuid))))
    }

    /** What a 1.50.0 server lists in its state (cycle and nutrients on). */
    private val server150 = WireJson.decodeFromString(
        StateResponse.serializer(),
        """
        {"wantedTypes":["WeightRecord","BodyFatRecord","LeanBodyMassRecord","BloodPressureRecord",
          "RestingHeartRateRecord","HeartRateVariabilityRmssdRecord","OxygenSaturationRecord",
          "RespiratoryRateRecord","BloodGlucoseRecord","BodyTemperatureRecord","Vo2MaxRecord",
          "BodyWaterMassRecord","BoneMassRecord","HeartRateRecord","SleepSessionRecord",
          "ExerciseSessionRecord","NutritionRecord","MenstruationFlowRecord","MenstruationPeriodRecord",
          "MindfulnessSessionRecord"],
         "wantedAggregates":["STEPS_COUNT_TOTAL","ACTIVE_CALORIES_TOTAL","DISTANCE_TOTAL",
          "HYDRATION_VOLUME_TOTAL","FLOORS_CLIMBED_TOTAL","HEART_RATE_BPM"],
         "capabilities":["record-origin"],"limits":{"maxItems":500,"maxSamples":5000,"maxBytes":4194304,
          "batchesPerMinute":60,"backfillWindowDays":7,"maxInFlight":1}}
        """.trimIndent(),
    )

    private val newTypes = listOf(
        "IntermenstrualBleedingRecord", "BasalBodyTemperatureRecord", "OvulationTestRecord",
        "CervicalMucusRecord", "SexualActivityRecord", "SkinTemperatureRecord", "HeightRecord",
        "BasalMetabolicRateRecord", "WheelchairPushesRecord",
    )

    @Test
    fun `a 1_50 server is neither asked for the new types nor sent them`() {
        val s = RecordKinds.select(RecordKinds.permissions(), server150)
        val names = s.kinds.map { it.name }
        newTypes.forEach { assertFalse(it, it in names) }
        // Nothing is reported missing for a type the server does not want.
        val none = RecordKinds.select(emptySet(), server150)
        newTypes.forEach { assertFalse(it, it in none.missing) }
        // The types 1.50 takes are still read.
        assertTrue(names.containsAll(listOf("WeightRecord", "MenstruationFlowRecord", "StepsRecord", "HydrationRecord")))
    }

    private val server151 = server150.copy(
        wantedTypes = server150.wantedTypes + newTypes.filterNot { it == "BasalMetabolicRateRecord" || it == "WheelchairPushesRecord" },
        wantedAggregates = server150.wantedAggregates + listOf(WireAggregate.BASAL_CALORIES, WireAggregate.WHEELCHAIR_PUSHES),
    )

    @Test
    fun `a 1_51 server gets every new type the user allowed`() {
        val names = RecordKinds.select(RecordKinds.permissions(), server151).kinds.map { it.name }
        assertTrue(names.toString(), names.containsAll(newTypes))
    }

    @Test
    fun `an existing user who has not allowed the new types is told once, the rest syncs`() {
        val denied = newTypes.map { kind(it).readPermission }.toSet()
        val s = RecordKinds.select(RecordKinds.permissions() - denied, server151)
        assertEquals(newTypes.toSet(), s.missing)
        assertTrue(s.kinds.any { it.name == "WeightRecord" })
        assertEquals(s.missing, SyncError.untold(s.missing, told = emptySet()))
        assertTrue(SyncError.untold(s.missing, told = s.missing).isEmpty())
    }

    @Test
    fun `a phone without skin temperature neither reads it nor counts it as missing`() {
        val s = RecordKinds.select(emptySet(), server151) { it.feature == null }
        assertFalse("SkinTemperatureRecord" in s.missing)
        assertTrue("HeightRecord" in s.missing)
    }

    @Test
    fun `total energy is still never read`() {
        assertFalse(RecordKinds.wanted(kind("TotalCaloriesBurnedRecord"), server151))
    }

    @Test
    fun `sessions carry their title and note, records how they came about`() {
        val m = Metadata.manualEntryWithId(uuid)
        val calm = MindfulnessSessionRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(600), endZoneOffset = plusOne,
            metadata = m, mindfulnessSessionType = MindfulnessSessionRecord.MINDFULNESS_SESSION_TYPE_MEDITATION,
            title = "  Body scan ", notes = "",
        )
        val o = encode("MindfulnessSessionRecord", calm)
        assertEquals("Body scan", o["title"]!!.jsonPrimitive.content)
        assertFalse("notes" in o)
        assertEquals(3, o["recordingMethod"]!!.jsonPrimitive.int)

        val auto = encode(
            "HeightRecord",
            HeightRecord(time = t, zoneOffset = plusOne, height = Length.meters(1.8), metadata = Metadata.unknownRecordingMethodWithId(uuid)),
        )
        assertFalse("an unknown method is left out", "recordingMethod" in auto)
    }

    @Test
    fun `a 1_50 server never receives how a record came about or a session's text`() {
        val batch = Batch(
            records = listOf(WireRecord(id = uuid, type = "SleepSessionRecord", recordingMethod = 2, title = "Nap", notes = "short")),
            aggregates = emptyList(),
            deletes = emptyList(),
        )
        val plain = batch.withoutDetail().records.single()
        assertNull(plain.recordingMethod)
        assertNull(plain.title)
        assertNull(plain.notes)
        assertTrue(StateResponse(capabilities = listOf("record-origin", "record-detail")).takesDetail)
        assertFalse(server150.takesDetail)
    }

    @Test
    fun `a capped title never ends in half an emoji`() {
        val title = "a".repeat(399) + "\uD83D\uDE00"
        assertEquals(399, RecordEncoder.text(title, 400)!!.length)
        assertEquals("ab", RecordEncoder.text("  ab ", 400))
        assertNull(RecordEncoder.text("   ", 400))
    }

    @Test
    fun `the batch counts bytes as the server does`() {
        assertEquals(3, dev.healthlog.sync.sync.utf8Size("abc"))
        assertEquals(6, dev.healthlog.sync.sync.utf8Size("记录"))
        assertEquals(4, dev.healthlog.sync.sync.utf8Size("\uD83D\uDE00"))
    }

    @Test
    fun `a meal sends the five nutrients a 1_51 server added, each in the export's unit`() {
        val meal = androidx.health.connect.client.records.NutritionRecord(
            startTime = t, startZoneOffset = plusOne, endTime = t.plusSeconds(600), endZoneOffset = plusOne,
            metadata = Metadata.manualEntryWithId(uuid),
            energyFromFat = Energy.kilocalories(190.0),
            transFat = androidx.health.connect.client.units.Mass.grams(0.4),
            unsaturatedFat = androidx.health.connect.client.units.Mass.grams(15.2),
            chloride = androidx.health.connect.client.units.Mass.milligrams(900.0),
            folicAcid = androidx.health.connect.client.units.Mass.micrograms(40.0),
        )
        val f = encode("NutritionRecord", meal)["fields"]!!.jsonObject
        assertEquals(setOf("energy_from_fat", "trans_fat", "unsaturated_fat", "chloride", "folic_acid"), f.keys)
        // Small calories for energy, grams for every mass, as the server maps them.
        assertEquals(190_000.0, f["energy_from_fat"]!!.jsonPrimitive.double, 0.001)
        assertEquals(0.4, f["trans_fat"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(15.2, f["unsaturated_fat"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(0.9, f["chloride"]!!.jsonPrimitive.double, 1e-9)
        assertEquals(0.00004, f["folic_acid"]!!.jsonPrimitive.double, 1e-12)
    }
}
