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
import dev.healthlog.sync.api.StateResponse
import kotlin.reflect.KClass

/**
 * What the user switches on or off as one before Health Connect asks for each
 * type, in the order shown. The names are stored.
 */
enum class DataGroup {
    ACTIVITY, BODY, SLEEP, NUTRITION, CYCLE;

    /**
     * Shown apart from the rest and off until the user switches it on. That
     * the server lists the cycle types proves no wish: it does so for every
     * account whose profile says female.
     */
    val sensitive: Boolean get() = this == CYCLE
}

/**
 * One Health Connect data type the app reads. Each has a use: its records go
 * out ([RecordEncoder.supports]), its day totals do ([summed]), or it is part
 * of a workout's detail ([inWorkouts]). A type without one is not in the list,
 * because every permission has to be explained, to the user and to Google Play.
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
    val group: DataGroup,
    /** A workout's sums or curve are read from this type; see [HealthConnectSource.workoutDetail]. */
    val inWorkouts: Boolean = false,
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
    /** By group, and within one in the order they are named to the user, the common ones first. */
    val all: List<RecordKind> = listOf(
        RecordKind("StepsRecord", StepsRecord::class, DataGroup.ACTIVITY, inWorkouts = true, summed = true),
        RecordKind("DistanceRecord", DistanceRecord::class, DataGroup.ACTIVITY, inWorkouts = true, summed = true),
        RecordKind("FloorsClimbedRecord", FloorsClimbedRecord::class, DataGroup.ACTIVITY, summed = true),
        RecordKind("ActiveCaloriesBurnedRecord", ActiveCaloriesBurnedRecord::class, DataGroup.ACTIVITY, inWorkouts = true, summed = true),
        RecordKind("ExerciseSessionRecord", ExerciseSessionRecord::class, DataGroup.ACTIVITY),
        RecordKind("ElevationGainedRecord", ElevationGainedRecord::class, DataGroup.ACTIVITY, inWorkouts = true),
        RecordKind("Vo2MaxRecord", Vo2MaxRecord::class, DataGroup.ACTIVITY),
        RecordKind("WheelchairPushesRecord", WheelchairPushesRecord::class, DataGroup.ACTIVITY, summed = true),
        RecordKind("WeightRecord", WeightRecord::class, DataGroup.BODY),
        RecordKind("BodyFatRecord", BodyFatRecord::class, DataGroup.BODY),
        RecordKind("BloodPressureRecord", BloodPressureRecord::class, DataGroup.BODY),
        RecordKind("HeartRateRecord", HeartRateRecord::class, DataGroup.BODY, inWorkouts = true),
        RecordKind("RestingHeartRateRecord", RestingHeartRateRecord::class, DataGroup.BODY),
        RecordKind("HeartRateVariabilityRmssdRecord", HeartRateVariabilityRmssdRecord::class, DataGroup.BODY),
        RecordKind("BloodGlucoseRecord", BloodGlucoseRecord::class, DataGroup.BODY),
        RecordKind("OxygenSaturationRecord", OxygenSaturationRecord::class, DataGroup.BODY),
        RecordKind("RespiratoryRateRecord", RespiratoryRateRecord::class, DataGroup.BODY),
        RecordKind("BodyTemperatureRecord", BodyTemperatureRecord::class, DataGroup.BODY),
        RecordKind(
            "SkinTemperatureRecord", SkinTemperatureRecord::class, DataGroup.BODY,
            feature = HealthConnectFeatures.FEATURE_SKIN_TEMPERATURE,
        ),
        RecordKind("HeightRecord", HeightRecord::class, DataGroup.BODY),
        RecordKind("LeanBodyMassRecord", LeanBodyMassRecord::class, DataGroup.BODY),
        RecordKind("BodyWaterMassRecord", BodyWaterMassRecord::class, DataGroup.BODY),
        RecordKind("BoneMassRecord", BoneMassRecord::class, DataGroup.BODY),
        RecordKind("BasalMetabolicRateRecord", BasalMetabolicRateRecord::class, DataGroup.BODY, summed = true, totalWithoutRecords = true),
        RecordKind("SleepSessionRecord", SleepSessionRecord::class, DataGroup.SLEEP),
        RecordKind(
            "MindfulnessSessionRecord", MindfulnessSessionRecord::class, DataGroup.SLEEP,
            feature = HealthConnectFeatures.FEATURE_MINDFULNESS_SESSION,
        ),
        RecordKind("HydrationRecord", HydrationRecord::class, DataGroup.NUTRITION, summed = true, clearsEmptyDays = true),
        RecordKind("NutritionRecord", NutritionRecord::class, DataGroup.NUTRITION),
        RecordKind("MenstruationFlowRecord", MenstruationFlowRecord::class, DataGroup.CYCLE),
        RecordKind("MenstruationPeriodRecord", MenstruationPeriodRecord::class, DataGroup.CYCLE),
        RecordKind("IntermenstrualBleedingRecord", IntermenstrualBleedingRecord::class, DataGroup.CYCLE),
        RecordKind("BasalBodyTemperatureRecord", BasalBodyTemperatureRecord::class, DataGroup.CYCLE),
        RecordKind("OvulationTestRecord", OvulationTestRecord::class, DataGroup.CYCLE),
        RecordKind("CervicalMucusRecord", CervicalMucusRecord::class, DataGroup.CYCLE),
        RecordKind("SexualActivityRecord", SexualActivityRecord::class, DataGroup.CYCLE),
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
     * The names of the types that are of use to this server: those it wants,
     * and those a workout's detail is read from when it takes that.
     */
    fun useful(state: StateResponse): Set<String> {
        val detail = state.takesWorkoutDetail && RecordEncoder.EXERCISE in state.wantedTypes
        return all.filter { wanted(it, state) || (it.inWorkouts && detail) }.map { it.name }.toSet()
    }

    /**
     * The types the app asks for and counts: [useful] to the server (null as
     * long as it has not said) and in no group the user switched [off].
     */
    fun chosen(useful: Set<String>?, off: Set<DataGroup>): List<RecordKind> =
        all.filter { (useful == null || it.name in useful) && it.group !in off }

    /**
     * The groups of [offered] that are on when the user comes to choose. A
     * new connection starts with the sensitive one in [off]. One from before
     * the app asked has nothing there: for it the group is on only when the
     * user allowed some of it.
     */
    fun preset(offered: List<RecordKind>, off: Set<DataGroup>, granted: Set<String>): Set<DataGroup> =
        offered.filter { it.group !in off && (!it.group.sensitive || it.readPermission in granted) }.map { it.group }.toSet()

    /**
     * The types a run reads: wanted by the server, allowed by the user and
     * supported by this Health Connect. [Selection.missing] are the [useful]
     * and supported ones the user has not allowed; the rest syncs without them.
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
        val useful = useful(state)
        val (allowed, missing) = all.filter { it.name in useful && available(it) }.partition { it.readPermission in granted }
        return Selection(
            kinds = allowed.filter { wanted(it, state) },
            missing = missing.map { it.name }.toSet(),
            inWorkouts = allowed.filter { it.inWorkouts }.map { it.name }.toSet(),
        )
    }

    /** [inWorkouts] are the types a workout's detail can be read from, see [RecordKind.inWorkouts]. */
    data class Selection(val kinds: List<RecordKind>, val missing: Set<String>, val inWorkouts: Set<String>)

    /** Whether the app may read any of [kinds]. */
    fun anyAllowed(granted: Set<String>, kinds: List<RecordKind>): Boolean = kinds.any { it.readPermission in granted }

    const val BACKGROUND = HealthPermission.PERMISSION_READ_HEALTH_DATA_IN_BACKGROUND
    const val HISTORY = HealthPermission.PERMISSION_READ_HEALTH_DATA_HISTORY

    /**
     * Reading every GPS track while the app is open. Not part of [permissions]:
     * Health Connect ignores a request for it and grants it only in its
     * settings or in the dialog for one workout's track. The client library
     * has no constant for it.
     */
    const val ROUTES = "android.permission.health.READ_EXERCISE_ROUTES"

    /** What Health Connect's dialog asks for when the user chose [kinds]. */
    fun permissions(kinds: List<RecordKind>): Set<String> =
        kinds.map { it.readPermission }.toSet() + BACKGROUND + HISTORY
}
