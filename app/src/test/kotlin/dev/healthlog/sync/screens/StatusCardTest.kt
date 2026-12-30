package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.health.Readiness
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.Work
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

    private fun show(running: Boolean, online: Boolean) = show(afterDrop, work = Work(running = running), net = Net(online = online))

    private fun show(
        s: Status,
        p: PermissionSummary = perms,
        work: Work = Work(),
        net: Net = Net(),
        paused: Int? = null,
        actions: MainActions = MainActions(),
    ) = compose.setContent {
        HealthLogTheme { StatusContent(s, p, actions, work = work, net = net, pausedHours = paused) }
    }

    @Test
    fun `a run at work after a drop shows syncing with its progress, not waiting`() {
        show(running = true, online = true)
        compose.onNodeWithText("Syncing").assertExists()
        compose.onNodeWithText("5 of 30", substring = true).assertExists()
        compose.onNodeWithText("Waiting for the network").assertDoesNotExist()
    }

    @Test
    fun `a paused import says so while its run still ends, and can be taken up again`() {
        show(afterDrop.copy(lastError = null, importPaused = true), work = Work(running = true))
        compose.onNodeWithText("Import paused").assertExists()
        compose.onNodeWithText("Syncing").assertDoesNotExist()
        compose.onNodeWithText("5 of 30", substring = true).assertExists()
        compose.onNodeWithText("Sync now").assertIsEnabled()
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

    private val hoursAgo = afterDrop.copy(
        lastSuccessAt = System.currentTimeMillis() - 30 * 3_600_000L, lastError = null, backfillPending = false,
    )

    @Test
    fun `a server that does not answer is named, with the last sync, and not blamed on the battery`() {
        show(hoursAgo.copy(lastError = SyncError.SERVER_UNREACHABLE), paused = 30)
        compose.onNodeWithText("Server not reachable").assertExists()
        compose.onNodeWithText("Last sync", substring = true).assertExists()
        compose.onNodeWithText("Synced").assertDoesNotExist()
        compose.onNodeWithText("No sync", substring = true).assertDoesNotExist()
    }

    @Test
    fun `a server and a Health Connect that both failed are both named, and a run may try again`() {
        show(hoursAgo.copy(lastError = SyncError.SERVER_AND_HEALTH_CONNECT_BUSY))
        compose.onNodeWithText("Server and Health Connect busy").assertExists()
        compose.onNodeWithText("Last sync", substring = true).assertExists()
        compose.onNodeWithText("Sync now").assertIsEnabled()
    }

    @Test
    fun `a run that waits for Wi-Fi says so, and the pause needs no other reason`() {
        show(hoursAgo.copy(wifiOnly = true), work = Work(queued = true, startsNow = true), net = Net(metered = true), paused = 30)
        compose.onNodeWithText("Waiting for Wi-Fi").assertExists()
        compose.onNodeWithText("Synced").assertDoesNotExist()
        compose.onNodeWithText("No sync", substring = true).assertDoesNotExist()
    }

    @Test
    fun `right after pairing the card asks for the data instead of showing an error`() {
        var opened = 0
        val nothing = perms.copy(grantedTypes = 0, background = false, history = false, checked = true)
        show(afterDrop.copy(lastError = null), nothing, actions = MainActions(onChooseData = { opened++ }))
        compose.onNodeWithText("No data chosen yet").assertExists()
        compose.onNodeWithText("No data allowed").assertDoesNotExist()
        compose.onNodeWithText("Sync now").assertDoesNotExist()
        // One button for it, not one per card.
        compose.onNodeWithText("Choose data").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `permissions taken back later are an error with the way to them`() {
        var opened = 0
        val nothing = perms.copy(grantedTypes = 0, background = false, history = false, checked = true)
        show(hoursAgo, nothing, actions = MainActions(onChooseData = { opened++ }))
        compose.onNodeWithText("No data allowed").assertExists()
        compose.onNodeWithText("Choose data").performClick()
        assertEquals(1, opened)
    }

    @Test
    fun `a run that has yet to start does not read as one at work`() {
        show(hoursAgo, work = Work(queued = true, startsNow = true))
        compose.onNodeWithText("Sync starts in a moment").assertExists()
        compose.onNodeWithText("Syncing").assertDoesNotExist()
    }

    private val monthsAgo = hoursAgo.copy(lastSuccessAt = System.currentTimeMillis() - 120 * 24 * 3_600_000L)

    @Test
    fun `permissions Android took back are explained, on any phone and after Later`() {
        val taken = perms.copy(
            grantedTypes = 0, background = false, history = false, checked = true,
            hibernates = true, vendorFix = Fix.NEVER_SLEEPING, batteryUnrestricted = false,
        )
        show(monthsAgo.copy(putOff = setOf(Hold.UNUSED.name, Hold.MAKER.name)), taken, paused = 120 * 24)
        compose.onNodeWithText("No data allowed").assertExists()
        compose.onNodeWithText("No sync for 120 days").assertExists()
        compose.onNodeWithText("Android pauses apps", substring = true).assertExists()
        compose.onNodeWithText("App info").assertExists()
        // It has happened, and Samsung's list takes no permissions away.
        compose.onNodeWithText("Later").assertDoesNotExist()
        compose.onNodeWithText("Samsung stops", substring = true).assertDoesNotExist()
    }

    @Test
    fun `permissions taken back on a phone that does not pause the app need no other reason`() {
        show(monthsAgo, perms.copy(grantedTypes = 0, background = false, history = false, checked = true), paused = 120 * 24)
        compose.onNodeWithText("No data allowed").assertExists()
        compose.onNodeWithText("No sync", substring = true).assertDoesNotExist()
    }
}
