package dev.healthlog.sync

import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.NutritionRecord
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Pressure
import dev.healthlog.sync.api.BatchRequest
import dev.healthlog.sync.api.HealthLogApi
import dev.healthlog.sync.api.WireJson
import dev.healthlog.sync.health.RecordEncoder
import dev.healthlog.sync.health.RecordKinds
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.double
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.Instant
import java.time.ZoneOffset

class RecordEncoderTest {
    private val t = Instant.parse("2026-11-28T06:40:00Z")
    private val plusOne = ZoneOffset.ofHours(1)
    private fun kind(name: String) = RecordKinds.byName(name)!!

    @Test
    fun `weight goes out in grams with the record id and device`() {
        val record = WeightRecord(
            time = t,
            zoneOffset = plusOne,
            weight = Mass.kilograms(82.35),
            metadata = Metadata.autoRecordedWithId(
                id = "0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c",
                device = Device(type = Device.TYPE_SCALE, manufacturer = "Withings", model = "Body+"),
            ),
        )
        val wire = RecordEncoder.encode(kind("WeightRecord"), record)

        assertEquals("WeightRecord", wire.type)
        assertEquals("0b7f3c2a-1d4e-4f5a-9b8c-7d6e5f4a3b2c", wire.id)
        assertEquals("2026-11-28T06:40:00Z", wire.time)
        assertEquals(3600, wire.zoneOffsetSeconds)
        assertNull(wire.startTime)
        assertEquals(Device.TYPE_SCALE, wire.deviceType)
        assertEquals("Withings", wire.deviceManufacturer)
        assertEquals(82_350.0, wire.fields["weight"]!!.jsonPrimitive.double, 0.001)
    }

    @Test
    fun `blood pressure keeps position and location codes`() {
        val record = BloodPressureRecord(
            time = t,
            zoneOffset = plusOne,
            systolic = Pressure.millimetersOfMercury(128.0),
            diastolic = Pressure.millimetersOfMercury(82.0),
            bodyPosition = BloodPressureRecord.BODY_POSITION_SITTING_DOWN,
            measurementLocation = BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_UPPER_ARM,
            metadata = Metadata.manualEntryWithId("bp-1"),
        )
        val f = RecordEncoder.fields(record)
        assertEquals(128.0, f["systolic"]!!.jsonPrimitive.double, 0.0)
        assertEquals(82.0, f["diastolic"]!!.jsonPrimitive.double, 0.0)
        assertEquals(BloodPressureRecord.BODY_POSITION_SITTING_DOWN, f["body_position"]!!.jsonPrimitive.int)
        assertEquals(BloodPressureRecord.MEASUREMENT_LOCATION_LEFT_UPPER_ARM, f["measurement_location"]!!.jsonPrimitive.int)
    }

    @Test
    fun `heart rate series sends every sample and counts them`() {
        val start = t
        val record = HeartRateRecord(
            startTime = start,
            startZoneOffset = plusOne,
            endTime = start.plusSeconds(120),
            endZoneOffset = plusOne,
            samples = listOf(
                HeartRateRecord.Sample(start, 61),
                HeartRateRecord.Sample(start.plusSeconds(60), 64),
                HeartRateRecord.Sample(start.plusSeconds(120), 66),
            ),
            metadata = Metadata.autoRecordedWithId("hr-1", Device(type = Device.TYPE_WATCH)),
        )
        val wire = RecordEncoder.encode(kind("HeartRateRecord"), record)
        assertEquals("2026-11-28T06:40:00Z", wire.startTime)
        assertEquals("2026-11-28T06:42:00Z", wire.endTime)
        assertEquals(3600, wire.startZoneOffsetSeconds)
        val samples = wire.fields["samples"]!!.jsonArray
        assertEquals(3, samples.size)
        assertEquals(64L, samples[1].jsonObject["beats_per_minute"]!!.jsonPrimitive.long)
        assertEquals("2026-11-28T06:41:00Z", samples[1].jsonObject["time"]!!.jsonPrimitive.content)
        assertEquals(3, RecordEncoder.sampleCount(record))
    }

    @Test
    fun `sleep session carries its stages`() {
        val start = Instant.parse("2026-11-27T22:31:00Z")
        val record = SleepSessionRecord(
            startTime = start,
            startZoneOffset = plusOne,
            endTime = start.plusSeconds(3600),
            endZoneOffset = plusOne,
            stages = listOf(
                SleepSessionRecord.Stage(start, start.plusSeconds(1800), SleepSessionRecord.STAGE_TYPE_LIGHT),
                SleepSessionRecord.Stage(start.plusSeconds(1800), start.plusSeconds(3600), SleepSessionRecord.STAGE_TYPE_DEEP),
            ),
            metadata = Metadata.autoRecordedWithId("sleep-1", Device(type = Device.TYPE_RING)),
        )
        val stages = RecordEncoder.fields(record)["stages"] as JsonArray
        assertEquals(2, stages.size)
        val deep = stages[1] as JsonObject
        assertEquals(SleepSessionRecord.STAGE_TYPE_DEEP, deep["stage_type"]!!.jsonPrimitive.int)
        assertEquals("2026-11-27T23:01:00Z", deep["stage_start_time"]!!.jsonPrimitive.content)
    }

    @Test
    fun `nutrition masses are grams, energy small calories, absent values left out`() {
        val record = NutritionRecord(
            startTime = t,
            startZoneOffset = plusOne,
            endTime = t.plusSeconds(600),
            endZoneOffset = plusOne,
            energy = Energy.kilocalories(500.0),
            protein = Mass.grams(30.0),
            vitaminC = Mass.milligrams(90.0),
            name = "Lunch",
            metadata = Metadata.manualEntryWithId("meal-1"),
        )
        val f = RecordEncoder.fields(record)
        assertEquals(500_000.0, f["energy"]!!.jsonPrimitive.double, 0.01)
        assertEquals(30.0, f["protein"]!!.jsonPrimitive.double, 0.0001)
        assertEquals(0.09, f["vitamin_c"]!!.jsonPrimitive.double, 0.0001)
        assertEquals("Lunch", f["name"]!!.jsonPrimitive.content)
        assertTrue("sugar" !in f)
    }

    @Test
    fun `steps are an interval record with a count`() {
        val record = StepsRecord(
            startTime = t,
            startZoneOffset = plusOne,
            endTime = t.plusSeconds(900),
            endZoneOffset = plusOne,
            count = 1200,
            metadata = Metadata.unknownRecordingMethodWithId("steps-1"),
        )
        assertEquals(1200L, RecordEncoder.fields(record)["count"]!!.jsonPrimitive.long)
    }

    @Test
    fun `batch envelope has records, aggregates and deletes and a stable idempotency key`() {
        val record = RecordEncoder.encode(
            kind("WeightRecord"),
            WeightRecord(time = t, zoneOffset = plusOne, weight = Mass.kilograms(80.0), metadata = Metadata.manualEntryWithId("w-1")),
        )
        val request = BatchRequest(installId = "install-1", trigger = "periodic", records = listOf(record), deletes = listOf("gone-1"))
        val body = HealthLogApi.encodeBatch(request)
        val json = WireJson.parseToJsonElement(body).jsonObject

        assertEquals("install-1", json["installId"]!!.jsonPrimitive.content)
        assertEquals(1, json["records"]!!.jsonArray.size)
        assertEquals(0, json["aggregates"]!!.jsonArray.size)
        assertEquals("gone-1", json["deletes"]!!.jsonArray[0].jsonPrimitive.content)
        // Unset optional envelope fields are left out, not sent as null.
        assertTrue("startTime" !in json["records"]!!.jsonArray[0].jsonObject)
        assertEquals(HealthLogApi.idempotencyKey(body), HealthLogApi.idempotencyKey(HealthLogApi.encodeBatch(request)))
        assertEquals(64, HealthLogApi.idempotencyKey(body).length)
    }

    @Test
    fun `every type has a unique wire name and a read permission`() {
        val names = RecordKinds.all.map { it.name }
        assertEquals(names.size, names.toSet().size)
        RecordKinds.all.forEach { assertTrue(it.readPermission.startsWith("android.permission.health.READ_")) }
        assertTrue(RecordKinds.permissions().contains(RecordKinds.BACKGROUND))
        assertTrue(RecordKinds.permissions().contains(RecordKinds.HISTORY))
    }
}
