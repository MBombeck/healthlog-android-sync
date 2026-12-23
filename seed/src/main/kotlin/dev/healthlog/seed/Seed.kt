package dev.healthlog.seed

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.PackageManager
import android.health.connect.HealthConnectManager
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
 *     am instrument -w --no-hidden-api-checks -e day 2026-01-31 -e grams 81400 dev.healthlog.seed/.Seed
 *
 * An instrumentation, because `am instrument -w` waits for it and says how it
 * ended. A failure is not caught and ends the process. Running it again for
 * the same day changes nothing, so it can be repeated until Health Connect,
 * which starts some time after the phone, is ready for it.
 */
class Seed : Instrumentation() {
    private lateinit var day: LocalDate
    private var grams = 0.0

    override fun onCreate(arguments: Bundle) {
        super.onCreate(arguments)
        day = LocalDate.parse(arguments.getString("day"))
        grams = arguments.getString("grams")!!.toDouble()
        start()
    }

    override fun onStart() {
        allow()
        val counted = runBlocking {
            val client = HealthConnectClient.getOrCreate(targetContext)
            client.insertRecords(day(day, grams))
            client.aggregate(
                AggregateRequest(setOf(StepsRecord.COUNT_TOTAL), TimeRangeFilter.between(day.atStartOfDay(), day.plusDays(1).atStartOfDay())),
            )[StepsRecord.COUNT_TOTAL]
        }
        check(counted == STEPS) { "Health Connect counts $counted steps" }
        finish(Activity.RESULT_OK, Bundle())
    }

    /**
     * Takes the permissions the way Health Connect's own dialog gives them.
     * That also puts the app on the list of those whose steps count towards a
     * day's total, which `pm grant` does not.
     */
    private fun allow() {
        val name = targetContext.packageName
        val wanted = targetContext.packageManager.getPackageInfo(name, PackageManager.GET_PERMISSIONS).requestedPermissions!!
        val manager = targetContext.getSystemService(HealthConnectManager::class.java)
        val grant = HealthConnectManager::class.java.getMethod("grantHealthPermission", String::class.java, String::class.java)
        uiAutomation.adoptShellPermissionIdentity("android.permission.MANAGE_HEALTH_PERMISSIONS")
        wanted.filter { it.startsWith("android.permission.health.") }.forEach { grant.invoke(manager, name, it) }
        uiAutomation.dropShellPermissionIdentity()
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
