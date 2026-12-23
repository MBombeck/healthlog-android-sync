package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.SyncError
import dev.healthlog.sync.api.PairingLink
import dev.healthlog.sync.sync.Net
import dev.healthlog.sync.sync.Work
import dev.healthlog.sync.ui.MainActions
import dev.healthlog.sync.ui.MainScreen
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.theme.HealthLogTheme
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** A pairing link, which any web page can open, names its server and waits for the user. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class LinkCardTest {
    @get:Rule
    val compose = createComposeRule()

    private val link = MutableStateFlow<PairingLink?>(null)
    private val asked = mutableListOf<Pair<String, String>>()
    private var answer: SyncApp.PairResult = SyncApp.PairResult.CodeInvalid
    private var exchange: suspend () -> SyncApp.PairResult = { answer }

    private fun show(server: String, paired: Boolean = false) {
        link.value = PairingLink(server, "hcp_1")
        val status = Status(
            paired = paired, server = if (paired) "https://home.example.org" else null, lastSuccessAt = null,
            lastError = null, lastSent = 0, backfillPending = true,
        )
        compose.setContent {
            HealthLogTheme {
                MainScreen(
                    status = flowOf(status),
                    work = flowOf(Work()),
                    net = flowOf(Net()),
                    importProgress = flowOf(emptyList()),
                    pairingLink = link,
                    permissions = MutableStateFlow(PermissionSummary()),
                    pausedHours = MutableStateFlow(null),
                    onPair = { s, c -> asked += s to c; exchange() },
                    actions = MainActions(onDropLink = { link.value = null }),
                )
            }
        }
    }

    @Test
    fun `the server stands on its own, and nothing is sent before Connect`() {
        show("https://health.example.org:8443")
        compose.onNodeWithText("Connect to this server?").assertExists()
        compose.onNodeWithText("health.example.org:8443").assertExists()
        assertTrue(asked.isEmpty())
        compose.onNodeWithText("Connect").performClick()
        assertEquals(listOf("https://health.example.org:8443" to "hcp_1"), asked)
        // Refused: it says so and stays, to try again or to cancel.
        compose.onNodeWithText("Code not valid").assertExists()
        compose.onNodeWithText("Connect").assertIsEnabled()
    }

    @Test
    fun `a cancelled link is gone and leaves the fields empty`() {
        show("https://health.example.org")
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("health.example.org", substring = true).assertDoesNotExist()
        compose.onNodeWithText("Or type it in").assertExists()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `Cancel is offered only while it can still keep the server out`() {
        exchange = { awaitCancellation() }
        show("https://health.example.org")
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Connect").assertIsNotEnabled()
        compose.onNodeWithText("Cancel").assertIsNotEnabled()
    }

    @Test
    fun `an address that hides its server cannot be connected to`() {
        show("https://healthlog.example.org@evil.example")
        compose.onNodeWithText("Address not valid").assertExists()
        compose.onNodeWithText("Connect").assertDoesNotExist()
    }

    @Test
    fun `on a connected phone the link asks before it replaces the connection`() {
        show("https://new.example.org", paired = true)
        compose.onNodeWithText("new.example.org").assertExists()
        compose.onNodeWithText("This replaces the connection to home.example.org.", substring = true).assertExists()
        compose.onNodeWithText("Cancel").performClick()
        compose.onNodeWithText("new.example.org").assertDoesNotExist()
        compose.onNodeWithText("Not synced yet").assertExists()
        assertTrue(asked.isEmpty())
    }

    @Test
    fun `a connection problem is told in the app's words`() {
        answer = SyncApp.PairResult.NoConnection(SyncError.CERTIFICATE)
        show("https://health.example.org")
        compose.onNodeWithText("Connect").performClick()
        compose.onNodeWithText("Certificate not valid").assertExists()
    }
}
