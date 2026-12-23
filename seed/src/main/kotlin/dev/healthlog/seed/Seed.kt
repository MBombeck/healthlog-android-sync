package dev.healthlog.seed

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle
import androidx.health.connect.client.HealthConnectClient
import androidx.health.connect.client.records.BloodPressureRecord
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.Record
import androidx.health.connect.client.records.SleepSessionRecord
import androidx.health.connect.client.records.StepsRecord
import androidx.health.connect.client.records.WeightRecord
import androidx.health.connect.client.records.metadata.Device
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Mass
import androidx.health.connect.client.units.Pressure
import kotlinx.coroutines.runBlocking
import java.time.LocalDate
import java.time.ZoneOffset

/**
 * Writes one day of made-up readings to Health Connect, the way another app on
 * the phone does. scripts/smoke.py runs it and compares what the sync app
 * sends with the values here:
 *
 *     am instrument -w -e day 2026-01-31 -e grams 81400 dev.healthlog.seed/.Seed
 *
 * An instrumentation, because `am instrument -w` waits for it and says how it
 * ended. A failure is not caught, so it ends the process and with it the walk.
 */
class Seed : Instrumentation() {
    private lateinit var records: List<Record>

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        records = day(
            LocalDate.parse(arguments.getString("day")),
            grams = arguments.getString("grams")!!.toDouble(),
        )
        start()
    }

    override fun onStart() {
        runBlocking { HealthConnectClient.getOrCreate(targetContext).insertRecords(records) }
        finish(Activity.RESULT_OK, Bundle())
    }

    private fun day(day: LocalDate, grams: Double): List<Record> {
        val utc = ZoneOffset.UTC
        fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).toInstant(utc)
        val watch = Device(type = Device.TYPE_WATCH, manufacturer = "Seed", model = "One")
        return listOf(
            WeightRecord(time = at(7), zoneOffset = utc, weight = Mass.grams(grams), metadata = Metadata.manualEntry()),
            BloodPressureRecord(
                time = at(7, 5), zoneOffset = utc,
                systolic = Pressure.millimetersOfMercury(121.0), diastolic = Pressure.millimetersOfMercury(79.0),
                metadata = Metadata.manualEntry(),
            ),
            SleepSessionRecord(
                startTime = at(1), startZoneOffset = utc, endTime = at(6), endZoneOffset = utc,
                stages = listOf(
                    SleepSessionRecord.Stage(at(1), at(3), SleepSessionRecord.STAGE_TYPE_LIGHT),
                    SleepSessionRecord.Stage(at(3), at(6), SleepSessionRecord.STAGE_TYPE_DEEP),
                ),
                metadata = Metadata.autoRecorded(watch),
            ),
            HeartRateRecord(
                startTime = at(8), startZoneOffset = utc, endTime = at(8, 2), endZoneOffset = utc,
                samples = listOf(HeartRateRecord.Sample(at(8), 61), HeartRateRecord.Sample(at(8, 1), 64)),
                metadata = Metadata.autoRecorded(watch),
            ),
            StepsRecord(
                startTime = at(9), startZoneOffset = utc, endTime = at(10), endZoneOffset = utc,
                count = 4321, metadata = Metadata.autoRecorded(watch),
            ),
            ExerciseSessionRecord(
                startTime = at(9), startZoneOffset = utc, endTime = at(10), endZoneOffset = utc,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                metadata = Metadata.activelyRecorded(watch),
            ),
        )
    }
}
