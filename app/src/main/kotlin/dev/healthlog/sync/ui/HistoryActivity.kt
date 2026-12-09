package dev.healthlog.sync.ui

import android.os.Bundle
import android.text.format.DateUtils
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import dev.healthlog.sync.R
import dev.healthlog.sync.Status
import dev.healthlog.sync.SyncApp
import dev.healthlog.sync.sync.RunEntry
import dev.healthlog.sync.sync.SourceSeen
import dev.healthlog.sync.sync.TypeProgress
import dev.healthlog.sync.ui.theme.CardTitle
import dev.healthlog.sync.ui.theme.HL
import dev.healthlog.sync.ui.theme.HLCard
import dev.healthlog.sync.ui.theme.HealthLogTheme
import dev.healthlog.sync.ui.theme.Page
import dev.healthlog.sync.ui.theme.PageHeader
import dev.healthlog.sync.ui.theme.Space
import dev.healthlog.sync.ui.theme.ValueRow
import java.text.NumberFormat

/**
 * What the app sent and what became of it: the apps it read from, the first
 * import per data type (kept after it is done), and the last runs that sent
 * something, each with what the server stored and what it skipped and why.
 * Kept on the phone only, and gone with Disconnect.
 */
class HistoryActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val app = application as SyncApp
        setContent {
            HealthLogTheme {
                val status by app.appState.status.collectAsState(initial = null)
                val totals by app.importTotals.collectAsState(initial = emptyList())
                status?.let { HistoryContent(it, totals) }
            }
        }
    }
}

@Composable
fun HistoryContent(s: Status, totals: List<TypeProgress>, now: Long = System.currentTimeMillis()) {
    Page {
        PageHeader(stringResource(R.string.history), null)
        if (s.sources.isNotEmpty()) SourcesCard(s.sources, now)
        if (totals.isNotEmpty()) ImportCard(totals)
        RunsCard(s.runs)
    }
}

@Composable
private fun SourcesCard(sources: Map<String, SourceSeen>, now: Long) {
    HLCard {
        Text(stringResource(R.string.history_sources), style = MaterialTheme.typography.titleMedium, color = HL.colors.textPrimary)
        Column(verticalArrangement = Arrangement.spacedBy(Space.xs)) {
            sources.entries.sortedByDescending { it.value.newest }.forEach { (pkg, seen) ->
                ValueRow(
                    appLabel(pkg),
                    DateUtils.getRelativeTimeSpanString(seen.newest, now, DateUtils.MINUTE_IN_MILLIS).toString(),
                )
            }
        }
    }
}

@Composable
private fun RunsCard(runs: List<RunEntry>) {
    val locale = LocalConfiguration.current.locales[0]
    val numbers = remember(locale) { NumberFormat.getIntegerInstance(locale) }
    val context = LocalContext.current
    HLCard {
        Text(stringResource(R.string.history_runs), style = MaterialTheme.typography.titleMedium, color = HL.colors.textPrimary)
        if (runs.isEmpty()) {
            Text(stringResource(R.string.history_empty), style = MaterialTheme.typography.bodyLarge, color = HL.colors.textSecondary)
        }
        Column(verticalArrangement = Arrangement.spacedBy(Space.sm)) {
            runs.forEach { run ->
                val whenText = DateUtils.formatDateTime(
                    context, run.at,
                    DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
                )
                val kind = stringResource(if (run.firstImport) R.string.import_title else R.string.history_run_live)
                CardTitle(
                    "$whenText, $kind",
                    listOfNotNull(
                        stringResource(R.string.history_run_counts, numbers.format(run.sent), numbers.format(run.stored)),
                        skippedLine(run.skipped, numbers),
                    ).joinToString("\n"),
                )
            }
        }
    }
}
