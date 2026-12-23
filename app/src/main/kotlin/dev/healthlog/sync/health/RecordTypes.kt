package dev.healthlog.sync.health

import androidx.health.connect.client.HealthConnectFeatures
import androidx.health.connect.client.permission.HealthPermission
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
import dev.healthlog.sync.api.StateResponse
import kotlin.reflect.KClass

/**
 * One Health Connect data type the app reads.
 *
 * [name] is the wire name and the key of the stored sync state. It is spelled
 * out instead of taken from the class, because R8 renames classes in release
 * builds.
 *
 * [summed] types (steps, energy, distance, resting energy, wheelchair
 * pushes) go to the server as day
 * totals from Health Connect's own aggregation, never as raw records: only
 * Health Connect knows the user's app priority and does not count phone and
 * watch twice.
 *
 * [clearsEmptyDays] is for a summed type whose total of 0 the server reads as
 * "nothing left on this day" (hydration): when a change emptied a day, the app
 * sends 0 for it. For the other summed types a 0 would be stored as a reading,
 * so an emptied day keeps its last total there. The first import never clears
 * a day.
 *
 * [totalWithoutRecords] is for a summed type Health Connect has a total of for
 * any day, with records or without (resting energy, which Android 14 and later
 * work out from weight and height, or from an average person when they know
 * neither). Its days count only from its first record on.
 *
 * [feature] is the Health Connect feature a type depends on, checked at
 * runtime; null means every Health Connect the app accepts has it.
 */
data class RecordKind(
    val name: String,
    val type: KClass<out Record>,
    val summed: Boolean = false,
    val feature: Int? = null,
    val clearsEmptyDays: Boolean = false,
    val totalWithoutRecords: Boolean = false,
) {
    val readPermission: String get() = HealthPermission.getReadPermission(type)
    val isHeartRate: Boolean get() = type == HeartRateRecord::class

    /** Oxygen saturation, sent hourly before the server's raw boundary when it takes that. */
    val isOxygen: Boolean get() = type == OxygenSaturationRecord::class
}

object RecordKinds {
    val all: List<RecordKind> = listOf(
        RecordKind("ActiveCaloriesBurnedRecord", ActiveCaloriesBurnedRecord::class, summed = true),
        RecordKind("BasalBodyTemperatureRecord", BasalBodyTemperatureRecord::class),
        RecordKind("BasalMetabolicRateRecord", BasalMetabolicRateRecord::class, summed = true, totalWithoutRecords = true),
        RecordKind("BloodGlucoseRecord", BloodGlucoseRecord::class),
        RecordKind("BloodPressureRecord", BloodPressureRecord::class),
        RecordKind("BodyFatRecord", BodyFatRecord::class),
        RecordKind("BodyTemperatureRecord", BodyTemperatureRecord::class),
        RecordKind("BodyWaterMassRecord", BodyWaterMassRecord::class),
        RecordKind("BoneMassRecord", BoneMassRecord::class),
        RecordKind("CervicalMucusRecord", CervicalMucusRecord::class),
        RecordKind("CyclingPedalingCadenceRecord", CyclingPedalingCadenceRecord::class),
        RecordKind("DistanceRecord", DistanceRecord::class, summed = true),
        RecordKind("ElevationGainedRecord", ElevationGainedRecord::class),
        RecordKind("ExerciseSessionRecord", ExerciseSessionRecord::class),
        RecordKind("FloorsClimbedRecord", FloorsClimbedRecord::class, summed = true),
        RecordKind("HeartRateRecord", HeartRateRecord::class),
        RecordKind("HeartRateVariabilityRmssdRecord", HeartRateVariabilityRmssdRecord::class),
        RecordKind("HeightRecord", HeightRecord::class),
        RecordKind("HydrationRecord", HydrationRecord::class, summed = true, clearsEmptyDays = true),
        RecordKind("IntermenstrualBleedingRecord", IntermenstrualBleedingRecord::class),
        RecordKind("LeanBodyMassRecord", LeanBodyMassRecord::class),
        RecordKind("MenstruationFlowRecord", MenstruationFlowRecord::class),
        RecordKind("MenstruationPeriodRecord", MenstruationPeriodRecord::class),
        RecordKind(
            "MindfulnessSessionRecord", MindfulnessSessionRecord::class,
            feature = HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        ),
        RecordKind("NutritionRecord", NutritionRecord::class),
        RecordKind("OvulationTestRecord", OvulationTestRecord::class),
        RecordKind("OxygenSaturationRecord", OxygenSaturationRecord::class),
        RecordKind("PowerRecord", PowerRecord::class),
        RecordKind("RespiratoryRateRecord", RespiratoryRateRecord::class),
        RecordKind("RestingHeartRateRecord", RestingHeartRateRecord::class),
        RecordKind("SexualActivityRecord", SexualActivityRecord::class),
        RecordKind(
            "SkinTemperatureRecord", SkinTemperatureRecord::class,
            feature = HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
        ),
        RecordKind("SleepSessionRecord", SleepSessionRecord::class),
        RecordKind("SpeedRecord", SpeedRecord::class),
        RecordKind("StepsCadenceRecord", StepsCadenceRecord::class),
        RecordKind("StepsRecord", StepsRecord::class, summed = true),
        RecordKind("TotalCaloriesBurnedRecord", TotalCaloriesBurnedRecord::class, summed = true),
        RecordKind("Vo2MaxRecord", Vo2MaxRecord::class),
        RecordKind("WeightRecord", WeightRecord::class),
        RecordKind("WheelchairPushesRecord", WheelchairPushesRecord::class, summed = true),
    )

    fun byName(name: String): RecordKind? = all.firstOrNull { it.name == name }

    /**
     * Whether this phone's Health Connect has the type. Mindfulness and skin
     * temperature came later and are missing on an older Health Connect, where
     * their permission can never be granted.
     */
    fun isAvailable(kind: RecordKind, features: HealthConnectFeatures): Boolean =
        kind.feature == null ||
            features.getFeatureStatus(kind.feature) == HealthConnectFeatures.FEATURE_STATUS_AVAILABLE

    /**
     * Whether a run reads this type for the server: a summed type when the
     * server takes its day total, any other when the server lists the type and
     * the app knows its shape.
     */
    fun wanted(kind: RecordKind, state: StateResponse): Boolean =
        if (kind.summed) {
            HealthConnectSource.dailyMetric(kind)?.first?.let { it in state.wantedAggregates } == true
        } else {
            kind.name in state.wantedTypes && RecordEncoder.supports(kind)
        }

    /**
     * The types a run reads: wanted by the server, allowed by the user and
     * supported by this Health Connect. [Selection.missing] are the wanted and
     * supported ones the user has not allowed; the rest syncs without them.
     *
     * A server before 1.50 lists neither hydration nor the menstruation types,
     * so they are not read and nothing it can't take is sent. Once the server
     * lists them, the next run takes a change token and reads their history.
     * The same holds for a type the server dropped and lists again (a module
     * switched off and on): the engine forgot its progress in between.
     */
    fun select(
        granted: Set<String>,
        state: StateResponse,
        available: (RecordKind) -> Boolean = { true },
    ): Selection {
        val candidates = all.filter { wanted(it, state) && available(it) }
        val (allowed, missing) = candidates.partition { it.readPermission in granted }
        return Selection(allowed, missing.map { it.name }.toSet())
    }

    data class Selection(val kinds: List<RecordKind>, val missing: Set<String>)

    /** Whether the app may read any type at all. */
    fun anyAllowed(granted: Set<String>): Boolean = all.any { it.readPermission in granted }

    const val BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    const val HISTORY = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY

    /**
     * Reading every GPS track while the app is open. Not part of [permissions]:
     * Health Connect ignores a request for it and grants it only in its
     * settings or in the dialog for one workout's track. The client library
     * has no constant for it.
     */
    const val ROUTES = "android.permission.health.READ_EXERCISE_ROUTES"

    /** Everything the app asks for in one Health Connect dialog. */
    fun permissions(kinds: List<RecordKind> = all): Set<String> =
        kinds.map { it.readPermission }.toSet() + BACKGROUND + HISTORY
}
