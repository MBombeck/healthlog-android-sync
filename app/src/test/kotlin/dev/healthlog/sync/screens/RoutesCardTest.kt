package dev.healthlog.sync.screens

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.healthlog.sync.Status
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.sync.Work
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
class RoutesCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val status = Status(
        paired = true, server = "https://healthlog.example.org", lastSuccessAt = 1_795_686_060_000L,
        lastError = null, lastSent = 0, backfillPending = false, routesWanted = true,
    )
    private val perms = PermissionSummary(
        readiness = Readiness.READY, grantedTypes = 30, totalTypes = 30, background = true, history = true, batteryUnrestricted = true,
    )

    private fun show(open: Int, s: Status = status, p: PermissionSummary = perms, actions: MainActions = MainActions(), running: Boolean = false) =
        compose.setContent { HealthLogTheme { StatusContent(s, p, actions, work = Work(running = running), openRoutes = open) } }

    @Test
    fun `a workout that waits for its track asks for it`() {
        var asked = 0
        show(1, actions = MainActions(onRoutes = { asked++ }))
        compose.onNodeWithText("1 workout is waiting for its route.").assertExists()
        compose.onNodeWithText("Allow").performScrollTo().performClick()
        assertEquals(1, asked)
    }

    @Test
    fun `nothing is asked when no track waits`() {
        show(0)
        compose.onNodeWithText("Workout routes").assertDoesNotExist()
    }

    @Test
    fun `nothing is asked when tracks are allowed already`() {
        show(3, p = perms.copy(routes = true))
        compose.onNodeWithText("Workout routes").assertDoesNotExist()
    }

    @Test
    fun `nothing is asked while a run is at work, which may be fetching them`() {
        show(3, running = true)
        compose.onNodeWithText("Workout routes").assertDoesNotExist()
    }

    @Test
    fun `nothing is asked when the server keeps no tracks`() {
        show(3, s = status.copy(routesWanted = false))
        compose.onNodeWithText("Workout routes").assertDoesNotExist()
    }
}
