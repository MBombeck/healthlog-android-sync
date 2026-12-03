package dev.healthlog.sync.ui

import androidx.annotation.StringRes
import dev.healthlog.sync.R

/**
 * The user-facing name of a data type, by its wire name. Spelled out per
 * type, because R8 renames the record classes in release builds.
 */
@StringRes
fun typeName(type: String): Int? = when (type) {
    "ActiveCaloriesBurnedRecord" -> R.string.type_active_calories
    "BasalBodyTemperatureRecord" -> R.string.type_basal_body_temperature
    "BasalMetabolicRateRecord" -> R.string.type_basal_metabolic_rate
    "BloodGlucoseRecord" -> R.string.type_blood_glucose
    "BloodPressureRecord" -> R.string.type_blood_pressure
    "BodyFatRecord" -> R.string.type_body_fat
    "BodyTemperatureRecord" -> R.string.type_body_temperature
    "BodyWaterMassRecord" -> R.string.type_body_water
    "BoneMassRecord" -> R.string.type_bone_mass
    "CervicalMucusRecord" -> R.string.type_cervical_mucus
    "CyclingPedalingCadenceRecord" -> R.string.type_cycling_cadence
    "DistanceRecord" -> R.string.type_distance
    "ElevationGainedRecord" -> R.string.type_elevation_gained
    "ExerciseSessionRecord" -> R.string.type_exercise
    "FloorsClimbedRecord" -> R.string.type_floors_climbed
    "HeartRateRecord" -> R.string.type_heart_rate
    "HeartRateVariabilityRmssdRecord" -> R.string.type_hrv
    "HeightRecord" -> R.string.type_height
    "HydrationRecord" -> R.string.type_hydration
    "IntermenstrualBleedingRecord" -> R.string.type_intermenstrual_bleeding
    "LeanBodyMassRecord" -> R.string.type_lean_body_mass
    "MenstruationFlowRecord" -> R.string.type_menstruation_flow
    "MenstruationPeriodRecord" -> R.string.type_menstruation_period
    "MindfulnessSessionRecord" -> R.string.type_mindfulness
    "NutritionRecord" -> R.string.type_nutrition
    "OvulationTestRecord" -> R.string.type_ovulation_test
    "OxygenSaturationRecord" -> R.string.type_oxygen_saturation
    "PowerRecord" -> R.string.type_power
    "RespiratoryRateRecord" -> R.string.type_respiratory_rate
    "RestingHeartRateRecord" -> R.string.type_resting_heart_rate
    "SexualActivityRecord" -> R.string.type_sexual_activity
    "SkinTemperatureRecord" -> R.string.type_skin_temperature
    "SleepSessionRecord" -> R.string.type_sleep
    "SpeedRecord" -> R.string.type_speed
    "StepsCadenceRecord" -> R.string.type_steps_cadence
    "StepsRecord" -> R.string.type_steps
    "TotalCaloriesBurnedRecord" -> R.string.type_total_calories
    "Vo2MaxRecord" -> R.string.type_vo2_max
    "WeightRecord" -> R.string.type_weight
    "WheelchairPushesRecord" -> R.string.type_wheelchair_pushes
    else -> null
}
