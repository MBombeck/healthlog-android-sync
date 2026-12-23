package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.ui.Background
import dev.healthlog.sync.ui.Fix
import dev.healthlog.sync.ui.Hold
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
class BackgroundCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val now = 1_795_686_060_000L
    private val synced = Status(
        paired = true,
        server = "https://healthlog.example.org",
        lastSuccessAt = now - 31 * 3_600_000L,
        lastError = null,
        lastSent = 0,
        backfillPending = false,
    )
    private val exempt = PermissionSummary(
        readiness = Readiness.READY,
        grantedTypes = 30,
        totalTypes = 30,
        background = true,
        history = true,
        batteryUnrestricted = true,
    )

    private fun show(s: Status = synced, p: PermissionSummary = exempt, paused: Int? = null, actions: MainActions = MainActions()) =
        compose.setContent { HealthLogTheme { StatusContent(s, p, actions, pausedHours = paused, now = now) } }

    @Test
    fun `an exempt app that has run shows no background card`() {
        show()
        compose.onNodeWithText("Battery limits").assertDoesNotExist()
        compose.onNodeWithText("No sync", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a pause on a Samsung phone leads to the apps that never sleep`() {
        val tapped = mutableListOf<Fix>()
        show(p = exempt.copy(vendorFix = Fix.NEVER_SLEEPING), paused = 31, actions = MainActions(onFix = { tapped += it }))
        compose.onNodeWithText("No sync for 31 hours").assertExists()
        compose.onNodeWithText("Samsung stops apps", substring = true).assertExists()
        compose.onNodeWithText("Later").assertDoesNotExist()
        compose.onNodeWithText("Never sleeping apps").performClick()
        assertEquals(listOf(Fix.NEVER_SLEEPING), tapped)
    }

    @Test
    fun `an exempt Samsung phone is told of the list before anything stops, and may put it off`() {
        val later = mutableListOf<Hold>()
        show(p = exempt.copy(vendorFix = Fix.NEVER_SLEEPING), actions = MainActions(onLater = { later += it }))
        compose.onNodeWithText("Sleeping apps").assertExists()
        // Samsung has a list of that name too, and it does the opposite.
        compose.onNodeWithText("list \"Never sleeping apps\"", substring = true).assertExists()
        compose.onNodeWithText("Later").performClick()
        assertEquals(listOf(Hold.MAKER), later)
    }

    @Test
    fun `the pause for unused apps is explained and leads to the app info`() {
        val tapped = mutableListOf<Fix>()
        show(p = exempt.copy(hibernates = true), actions = MainActions(onFix = { tapped += it }))
        compose.onNodeWithText("Unused apps").assertExists()
        compose.onNodeWithText("App info").performClick()
        assertEquals(listOf(Fix.APP_INFO), tapped)
    }

    @Test
    fun `a long pause counts in days`() {
        show(paused = 75)
        compose.onNodeWithText("No sync for 3 days").assertExists()
    }

    @Test
    fun `a pause the error already explains shows no second card`() {
        show(s = synced.copy(lastError = SyncError.UNAUTHORIZED), paused = 31)
        compose.onNodeWithText("No sync", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a rarely started app says so and asks for the exemption`() {
        val tapped = mutableListOf<Fix>()
        show(
            s = synced.copy(standbyBucket = Background.BUCKET_RARE),
            p = exempt.copy(batteryUnrestricted = false),
            actions = MainActions(onFix = { tapped += it }),
        )
        compose.onNodeWithText("Rarely started").assertExists()
        compose.onNodeWithText("Allow").performClick()
        assertEquals(listOf(Fix.ALLOW), tapped)
    }

    @Test
    fun `the last sync shows beside a transient error`() {
        show(s = synced.copy(lastSuccessAt = now - 2 * 3_600_000L, lastError = SyncError.SERVER))
        compose.onNodeWithText("Last sync", substring = true).assertExists()
    }

    @Test
    fun `only Wi-Fi toggles from its row`() {
        val toggled = mutableListOf<Boolean>()
        show(actions = MainActions(onWifiOnly = { toggled += it }))
        // The row sits at the foot of the page, below the first screen.
        compose.onNodeWithText("Only on Wi-Fi").performScrollTo().assertIsOff().performClick()
        assertEquals(listOf(true), toggled)
    }
}
