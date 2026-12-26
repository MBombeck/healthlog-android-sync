package dev.healthlog.sync.screens

import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.assertIsDisplayed
import dev.healthlog.sync.Status
import dev.healthlog.sync.sync.RunEntry
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.sync.Work
import dev.healthlog.sync.ui.HistoryContent
import dev.healthlog.sync.ui.MainActions
import dev.healthlog.sync.ui.PermissionSummary
import dev.healthlog.sync.ui.StatusContent
import dev.healthlog.sync.ui.theme.HealthLogTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "en-w411dp-h891dp-xxhdpi")
class ImportListTest {
    @get:Rule
    val compose = createComposeRule()

    private val importing = Status(
        paired = true, server = "https://healthlog.example.org", lastSuccessAt = null,
        lastError = null, lastSent = 0, backfillPending = true, backfillDone = 1, backfillTotal = 2,
    )
    private val rows = listOf(
        TypeProgress("HeartRateRecord", done = true, sent = 48_210),
        TypeProgress("StepsRecord", done = false, sent = 1_906),
    )

    private fun show(status: Status, rows: List<TypeProgress>) = compose.setContent {
        HealthLogTheme { StatusContent(status, PermissionSummary(), MainActions(), work = Work(running = true), importRows = rows) }
    }

    @Test
    fun `each type is read out with its name and how far it is`() {
        show(importing, rows)
        compose.onNodeWithText("Import").assertIsDisplayed()
        compose.onNodeWithContentDescription("Heart rate, done").assertExists()
        compose.onNodeWithContentDescription("Steps, 1,906 entries so far").assertExists()
    }

    @Test
    fun `the list is gone once the first import is through`() {
        show(importing.copy(backfillPending = false), rows)
        compose.onAllNodesWithText("Import").assertCountEquals(0)
    }

    @Test
    fun `a counted type reads out what the server stored and, only when there is any, what it skipped`() {
        show(
            importing,
            listOf(
                TypeProgress("WeightRecord", done = true, sent = 731, stored = 12, skipped = mapOf("same_reading_other_source" to 719L)),
                TypeProgress("StepsRecord", done = false, sent = 1_906, stored = 1_906),
                TypeProgress("HeartRateRecord", done = true, sent = 9, stored = 7, skipped = mapOf("stale" to 1L), partial = 1),
            ),
        )
        compose.onNodeWithContentDescription("Weight, 12 stored, done, Skipped: 719 already there").assertExists()
        compose.onNodeWithContentDescription("Heart rate, 7 stored, done, 1 partly stored, Skipped: 1 already there").assertExists()
        // Nothing skipped: the read-out ends at the count.
        compose.onNodeWithContentDescription("Steps, 1,906 stored").assertExists()
    }

    @Test
    fun `the history says of a sync what was only partly stored, and nothing where all of it was`() {
        val run = RunEntry(at = 0, firstImport = false, sent = 3, stored = 2, partial = 1)
        compose.setContent {
            HealthLogTheme { HistoryContent(importing.copy(runs = listOf(run, run.copy(stored = 3, partial = 0))), emptyList()) }
        }
        compose.onNodeWithText("3 sent, 2 stored\n1 partly stored").assertExists()
        compose.onNodeWithText("3 sent, 3 stored").assertExists()
    }
}
