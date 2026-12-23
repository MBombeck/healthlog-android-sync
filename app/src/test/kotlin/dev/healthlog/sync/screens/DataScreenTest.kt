package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.health.RecordKinds
import dev.healthlog.sync.ui.DataContent
import dev.healthlog.sync.ui.MainActions
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.StatusContent
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** The screen in front of Health Connect's dialog. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class DataScreenTest {
    @get:Rule
    val compose = createComposeRule()

    private val went = mutableListOf<Set<DataGroup>>()
    private var retried = 0

    private fun show(offered: List<RecordKind>?, problem: String? = null) = compose.setContent {
        HealthLogTheme {
            DataContent(
                "health.example.org:8443", offered, RecordKinds.preset(offered.orEmpty(), emptySet(), emptySet()), problem,
                onContinue = { went += it }, onRetry = { retried++ }, onPrivacy = {},
            )
        }
    }

    @Test
    fun `it says what goes where, also with the app closed, and that the history goes along`() {
        show(RecordKinds.all)
        for (part in listOf("from Health Connect", "health.example.org:8443", "when the app is closed or not in use", "whole history")) {
            compose.onNodeWithText(part, substring = true).assertExists()
        }
        // The types are named, not only their groups.
        compose.onNodeWithText("Blood pressure", substring = true).assertExists()
        assertTrue(went.isEmpty())
    }

    @Test
    fun `the cycle is off, and going on takes what is switched on`() {
        show(RecordKinds.all)
        compose.onNodeWithText("Cycle and sexual activity").performScrollTo().assertIsOff()
        compose.onNodeWithText("Food and water").performScrollTo().assertIsOn().performClick()
        compose.onNodeWithText("Continue to Health Connect").performScrollTo().performClick()
        assertEquals(listOf(setOf(DataGroup.ACTIVITY, DataGroup.BODY, DataGroup.SLEEP)), went)
        compose.onNodeWithText("Cycle and sexual activity").performScrollTo().performClick()
        compose.onNodeWithText("Continue to Health Connect").performScrollTo().performClick()
        assertEquals(setOf(DataGroup.ACTIVITY, DataGroup.BODY, DataGroup.SLEEP, DataGroup.CYCLE), went.last())
    }

    @Test
    fun `only what the server takes is offered, and nothing switched on leads nowhere`() {
        show(listOf(RecordKinds.byName("WeightRecord")!!))
        compose.onNodeWithText("Cycle and sexual activity").assertDoesNotExist()
        compose.onNodeWithText("Activity and workouts").assertDoesNotExist()
        compose.onNodeWithText("Continue to Health Connect").assertIsEnabled()
        compose.onNodeWithText("Body and vitals").performClick()
        compose.onNodeWithText("Continue to Health Connect").assertIsNotEnabled()
    }

    @Test
    fun `without the server's answer there is no way on, only another try`() {
        show(offered = null, problem = SyncError.SERVER_UNREACHABLE)
        compose.onNodeWithText("Continue to Health Connect").assertDoesNotExist()
        compose.onNodeWithText("Server not reachable").assertExists()
        compose.onNodeWithText("Try again").performClick()
        assertEquals(1, retried)
    }

    @Test
    fun `Health Connect's own settings are no way around the text`() {
        val fresh = Status(
            paired = true, server = "https://health.example.org", lastSuccessAt = null, lastError = null, lastSent = 0,
            backfillPending = true, agreed = false,
        )
        var chose = 0
        val left = PermissionSummary(grantedTypes = 30, totalTypes = 30, background = true, history = true, checked = true)
        compose.setContent { HealthLogTheme { StatusContent(fresh, left, MainActions(onChooseData = { chose++ })) } }
        compose.onNodeWithText("Open Health Connect").assertDoesNotExist()
        compose.onNodeWithText("Choose data").performClick()
        assertEquals(1, chose)
    }
}
