package dev.healthlog.sync.screens

import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.ui.MainActions
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.StatusContent
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A connection drop in the middle of a first import: the run stopped with
 * "offline", the network came back and the next run is sending again. The
 * card follows the work, not the code the failed run left behind.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class StatusCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val afterDrop = Status(
        paired = true,
        server = "https://healthlog.example.org",
        lastSuccessAt = null,
        lastError = SyncError.OFFLINE,
        lastSent = 0,
        backfillPending = true,
        backfillDone = 5,
        backfillTotal = 30,
    )
    private val perms = PermissionSummary(
        readiness = Readiness.READY,
        grantedTypes = 30,
        totalTypes = 30,
        background = true,
        history = true,
        batteryUnrestricted = true,
    )

    private fun show(running: Boolean, online: Boolean) = compose.setContent {
        HealthLogTheme { StatusContent(afterDrop, perms, MainActions(), running = running, online = online) }
    }

    @Test
    fun `a run at work after a drop shows syncing with its progress, not waiting`() {
        show(running = true, online = true)
        compose.onNodeWithText("Syncing").assertExists()
        compose.onNodeWithText("5 of 30", substring = true).assertExists()
        compose.onNodeWithText("Waiting for the network").assertDoesNotExist()
    }

    @Test
    fun `with the network back and the retry not started yet, nothing says waiting`() {
        show(running = false, online = true)
        compose.onNodeWithText("Waiting for the network").assertDoesNotExist()
    }

    @Test
    fun `waiting shows while there is no network for the queued run`() {
        show(running = false, online = false)
        compose.onNodeWithText("Waiting for the network").assertExists()
    }
}
