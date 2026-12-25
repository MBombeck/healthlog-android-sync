package dev.healthlog.sync.screens

import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.ui.PairingContent
import dev.healthlog.sync.ui.Samples
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What a screen reader gets: headings to jump between, answers it reads out, rows that say what they are. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en")
class ScreenReaderTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun `cards can be jumped to, a value is read with its label, and a row that leads on is a button`() {
        compose.setContent { HealthLogTheme { Samples.all.first { it.toString() == "05-status-synced" }.content() } }
        for (title in listOf("HealthLog Sync", "Synced", "Access")) compose.onNodeWithText(title).assert(isHeading())
        compose.onNodeWithText("Background").assertTextEquals("Background", "On")
        compose.onNodeWithText("Privacy policy").assert(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Button))
    }

    @Test
    fun `what went wrong while pairing is read out`() {
        compose.setContent {
            HealthLogTheme {
                PairingContent(
                    "healthlog.example.org", "hcp_1", {}, {}, busy = false, problem = SyncApp.PairResult.CodeInvalid,
                    notice = null, onConnect = {}, onPrivacy = {},
                )
            }
        }
        compose.onNodeWithText("Code not valid").assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
    }
}
