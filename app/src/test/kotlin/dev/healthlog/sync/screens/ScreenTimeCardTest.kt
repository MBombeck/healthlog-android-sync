package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.healthlog.sync.Status
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.ui.MainActions
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.StatusContent
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class ScreenTimeCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val now = 1_795_686_060_000L
    private val status = Status(
        paired = true,
        server = "https://healthlog.example.org",
        lastSuccessAt = now - 60_000L,
        lastError = null,
        lastSent = 0,
        backfillPending = false,
        screenTimeWanted = true,
    )
    private val perms = PermissionSummary(
        readiness = Readiness.READY,
        grantedTypes = 30,
        totalTypes = 30,
        background = true,
        history = true,
        batteryUnrestricted = true,
    )

    private fun show(s: Status = status, p: PermissionSummary = perms, actions: MainActions = MainActions()) =
        compose.setContent { HealthLogTheme { StatusContent(s, p, actions, now = now) } }

    @Test
    fun `a server without screen time shows no card`() {
        show(s = status.copy(screenTimeWanted = false))
        compose.onNodeWithText("Screen time").assertDoesNotExist()
    }

    @Test
    fun `without usage access the card asks for it and has no app switch`() {
        var opened = 0
        show(actions = MainActions(onUsageAccess = { opened++ }))
        compose.onNodeWithText("Include app names").assertDoesNotExist()
        compose.onNodeWithText("Allow usage access").performScrollTo().performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `with usage access app names are off until switched on`() {
        val toggled = mutableListOf<Boolean>()
        show(p = perms.copy(usageAccess = true), actions = MainActions(onScreenTimeApps = { toggled += it }))
        compose.onNodeWithText("Minutes per day, unlocks and app categories go to your server.").assertExists()
        compose.onNodeWithText("Include app names").performScrollTo().assertIsOff().performClick()
        assertEquals(listOf(true), toggled)
    }
}
