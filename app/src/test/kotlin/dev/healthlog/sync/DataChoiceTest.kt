package dev.healthlog.sync

import dev.healthlog.sync.api.StateResponse
import dev.healthlog.sync.api.WireAggregate
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.ui.PermissionSummary
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** What Health Connect is asked for: what the server has use for and the user left on, nothing else. */
class DataChoiceTest {
    private val everyday = StateResponse(
        wantedTypes = listOf("WeightRecord", "HeartRateRecord", "SleepSessionRecord", "ExerciseSessionRecord"),
        wantedAggregates = listOf(WireAggregate.STEPS, WireAggregate.ACTIVE_CALORIES, WireAggregate.DISTANCE, WireAggregate.HEART_RATE),
    )
    private val cycle = RecordKinds.all.filter { it.group == DataGroup.CYCLE }
    private val withCycle = everyday.copy(wantedTypes = everyday.wantedTypes + cycle.map { it.name })

    private fun read(vararg names: String) = names.map { "android.permission.health.READ_$it" }.toSet()

    private fun asked(state: StateResponse, off: Set<DataGroup> = emptySet()) =
        RecordKinds.permissions(RecordKinds.chosen(RecordKinds.useful(state), off))

    private val cyclePermissions = read(
        "BASAL_BODY_TEMPERATURE", "CERVICAL_MUCUS", "INTERMENSTRUAL_BLEEDING", "MENSTRUATION", "OVULATION_TEST", "SEXUAL_ACTIVITY",
    )

    @Test
    fun `the request holds what the server takes, with the background and the history`() {
        assertEquals(
            read("WEIGHT", "HEART_RATE", "SLEEP", "EXERCISE", "STEPS", "ACTIVE_CALORIES_BURNED", "DISTANCE") + RecordKinds.BACKGROUND + RecordKinds.HISTORY,
            asked(everyday),
        )
    }

    @Test
    fun `a server without cycle tracking is no reason to ask for any of it`() {
        assertEquals(cyclePermissions, cycle.map { it.readPermission }.toSet())
        assertTrue(asked(everyday).none { it in cyclePermissions })
        assertTrue(asked(withCycle).containsAll(cyclePermissions))
        assertTrue(asked(withCycle, off = setOf(DataGroup.CYCLE)).none { it in cyclePermissions })
    }

    @Test
    fun `what only a workout's detail is read from is asked for once the server takes that`() {
        val elevation = read("ELEVATION_GAINED").single()
        assertFalse(elevation in asked(everyday))
        val detail = everyday.copy(capabilities = listOf(StateResponse.WORKOUT_DETAIL))
        assertTrue(elevation in asked(detail))
        assertFalse(elevation in asked(detail.copy(wantedTypes = listOf("WeightRecord"))))
        assertFalse(elevation in asked(detail, off = setOf(DataGroup.ACTIVITY)))
        // Left out in Health Connect, it is named once like any other, although no run reads it for itself.
        val s = RecordKinds.select(asked(detail) - elevation, detail)
        assertEquals(setOf("ElevationGainedRecord"), s.missing)
        assertTrue(RecordKinds.select(asked(detail), detail).kinds.none { it.name == "ElevationGainedRecord" })
    }

    @Test
    fun `the cycle is off until the user switches it on, everything else is on`() {
        val offered = RecordKinds.chosen(RecordKinds.useful(withCycle), emptySet())
        val rest = setOf(DataGroup.ACTIVITY, DataGroup.BODY, DataGroup.SLEEP)
        assertEquals(rest, RecordKinds.preset(offered, off = emptySet(), granted = emptySet()))
        // Allowed before: the user did want it.
        val granted = read("MENSTRUATION")
        assertEquals(rest + DataGroup.CYCLE, RecordKinds.preset(offered, off = emptySet(), granted = granted))
        assertEquals(rest - DataGroup.SLEEP, RecordKinds.preset(offered, off = setOf(DataGroup.CYCLE, DataGroup.SLEEP), granted = granted))
    }

    @Test
    fun `a group switched off is neither read nor said to be missing, also with its permissions still there`() {
        val everything = RecordKinds.permissions(RecordKinds.all)
        val off = setOf(DataGroup.CYCLE, DataGroup.ACTIVITY)
        for (granted in listOf(everything, emptySet())) {
            val s = RecordKinds.select(granted, withCycle) { it.group !in off }
            assertEquals(
                setOf("WeightRecord", "HeartRateRecord", "SleepSessionRecord"),
                s.kinds.map { it.name }.toSet() + s.missing,
            )
        }
    }

    @Test
    fun `the access card counts what the server takes, the phone has and the user left on`() {
        val s = Status(
            paired = true, server = null, lastSuccessAt = null, lastError = null, lastSent = 0, backfillPending = true,
            usefulTypes = RecordKinds.useful(withCycle), groupsOff = setOf(DataGroup.CYCLE),
        )
        val held = PermissionSummary(
            checked = true, granted = read("WEIGHT", "SLEEP", "MENSTRUATION", "HYDRATION"),
            available = RecordKinds.all.filter { it.name != "SleepSessionRecord" },
        )
        val counted = held.counted(s)
        assertEquals(1 to 6, counted.grantedTypes to counted.totalTypes)
        // One permission stands for the days and the periods.
        assertEquals(3, held.counted(s.copy(groupsOff = emptySet())).grantedTypes)
        // Before Health Connect has answered there is nothing to count.
        assertEquals(PermissionSummary(), PermissionSummary().counted(s))
    }

    @Test
    fun `Health Connect's dialog opens from one place, behind the text about the data`() {
        val source = File("src/main/kotlin").walk().filter { it.extension == "kt" }.map { it.readText() }.toList()
        val launch = Regex("""requestPermissions\.launch\(""")
        assertEquals(1, source.sumOf { launch.findAll(it).count() })
        val activity = source.single { launch.containsMatchIn(it) }
        val behind = activity.substringAfter("private fun goToHealthConnect(").substringBefore("\n    }\n")
        assertTrue(launch.containsMatchIn(behind))
        assertTrue(behind.indexOf("appState.agree(") in 0 until behind.indexOf("requestPermissions.launch("))
        assertEquals(1, Regex("::goToHealthConnect").findAll(activity).count())
    }
}
