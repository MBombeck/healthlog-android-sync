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
import androidx.health.connect.client.request.AggregateRequest
import androidx.health.connect.client.time.TimeRangeFilter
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
 * ended: with OK once the day is written and Health Connect counts its steps.
 * Running it again for the same day changes nothing.
 */
class Seed : Instrumentation() {
    private lateinit var day: LocalDate
    private var grams = 0.0
    private var written = emptyList<String>()
    private var op = "write"
    private var types = setOf("weight", "sleep", "heart")

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        day = LocalDate.parse(arguments.getString("day"))
        grams = arguments.getString("grams")!!.toDouble()
        op = arguments.getString("op") ?: "write"
        arguments.getString("types")?.let { types = it.split(",").toSet() }
        start()
    }

    override fun onStart() {
        if (op != "write") return change()
        val counted = runBlocking {
            val client = HealthConnectClient.getOrCreate(targetContext)
            written = client.insertRecords(day(day, grams)).recordIdsList
            client.aggregate(
                AggregateRequest(setOf(StepsRecord.COUNT_TOTAL), TimeRangeFilter.between(day.atStartOfDay(), day.plusDays(1).atStartOfDay())),
            )[StepsRecord.COUNT_TOTAL]
        }
        finish(
            if (counted == STEPS) Activity.RESULT_OK else Activity.RESULT_CANCELED,
            Bundle().apply { putString("counted", counted.toString()); putString("ids", written.joinToString(",")) },
        )
    }

    /** Deletes what the day has of [types], and for "rewrite" writes it again with other values under the same names. */
    private fun change() {
        val ids = runBlocking {
            val client = HealthConnectClient.getOrCreate(targetContext)
            for (what in types) {
                val kind = when (what) { "weight" -> WeightRecord::class; "sleep" -> SleepSessionRecord::class; else -> HeartRateRecord::class }
                client.deleteRecords(kind, emptyList(), listOf("$what-$day"))
            }
            if (op == "rewrite") client.insertRecords(day(day, grams).mapNotNull(::revised)).recordIdsList else emptyList()
        }
        finish(Activity.RESULT_OK, Bundle().apply { putString("ids", ids.joinToString(",")) })
    }

    private fun revised(r: Record): Record? {
        val utc = ZoneOffset.UTC
        fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).toInstant(utc)
        return when {
            r is WeightRecord && "weight" in types -> r
            r is SleepSessionRecord && "sleep" in types -> SleepSessionRecord(
                startTime = at(1), startZoneOffset = utc, endTime = at(6, 30), endZoneOffset = utc,
                stages = listOf(
                    SleepSessionRecord.Stage(at(1), at(2), SleepSessionRecord.STAGE_TYPE_LIGHT),
                    SleepSessionRecord.Stage(at(2), at(5), SleepSessionRecord.STAGE_TYPE_DEEP),
                    SleepSessionRecord.Stage(at(5), at(6, 30), SleepSessionRecord.STAGE_TYPE_REM),
                ),
                metadata = r.metadata,
            )
            r is HeartRateRecord && "heart" in types -> HeartRateRecord(
                startTime = at(8), startZoneOffset = utc, endTime = at(8, 3), endZoneOffset = utc,
                samples = listOf(HeartRateRecord.Sample(at(8), 71), HeartRateRecord.Sample(at(8, 1), 74), HeartRateRecord.Sample(at(8, 2), 77)),
                metadata = r.metadata,
            )
            else -> null
        }
    }

    private fun day(day: LocalDate, grams: Double): List<Record> {
        val utc = ZoneOffset.UTC
        fun at(hour: Int, minute: Int = 0) = day.atTime(hour, minute).toInstant(utc)
        val watch = Device(type = Device.TYPE_WATCH, manufacturer = "Seed", model = "One")
        // Under the same name a record written again takes the place of the first.
        fun typed(what: String) = Metadata.manualEntry(clientRecordId = "$what-$day")
        fun measured(what: String) = Metadata.autoRecorded(device = watch, clientRecordId = "$what-$day")
        return listOf(
            WeightRecord(time = at(7), zoneOffset = utc, weight = Mass.grams(grams), metadata = typed("weight")),
            BloodPressureRecord(
                time = at(7, 5), zoneOffset = utc,
                systolic = Pressure.millimetersOfMercury(121.0), diastolic = Pressure.millimetersOfMercury(79.0),
                metadata = typed("pressure"),
            ),
            SleepSessionRecord(
                startTime = at(1), startZoneOffset = utc, endTime = at(6), endZoneOffset = utc,
                stages = listOf(
                    SleepSessionRecord.Stage(at(1), at(3), SleepSessionRecord.STAGE_TYPE_LIGHT),
                    SleepSessionRecord.Stage(at(3), at(6), SleepSessionRecord.STAGE_TYPE_DEEP),
                ),
                metadata = measured("sleep"),
            ),
            HeartRateRecord(
                startTime = at(8), startZoneOffset = utc, endTime = at(8, 2), endZoneOffset = utc,
                samples = listOf(HeartRateRecord.Sample(at(8), 61), HeartRateRecord.Sample(at(8, 1), 64)),
                metadata = measured("heart"),
            ),
            StepsRecord(
                startTime = at(9), startZoneOffset = utc, endTime = at(10), endZoneOffset = utc,
                count = STEPS, metadata = measured("steps"),
            ),
            ExerciseSessionRecord(
                startTime = at(9), startZoneOffset = utc, endTime = at(10), endZoneOffset = utc,
                exerciseType = ExerciseSessionRecord.EXERCISE_TYPE_RUNNING,
                metadata = Metadata.activelyRecorded(device = watch, clientRecordId = "run-$day"),
            ),
        )
    }

    private companion object {
        const val STEPS = 4321L
    }
}
