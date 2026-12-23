package dev.healthlog.sync.ui

import androidx.annotation.StringRes
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import dev.healthlog.sync.R
import dev.healthlog.sync.health.DataGroup
import dev.healthlog.sync.health.RecordKind
import dev.healthlog.sync.ui.theme.CardTitle
import dev.healthlog.sync.ui.theme.HL
import dev.healthlog.sync.ui.theme.HLCard
import dev.healthlog.sync.ui.theme.NavRow
import dev.healthlog.sync.ui.theme.Page
import dev.healthlog.sync.ui.theme.PageHeader
import dev.healthlog.sync.ui.theme.PrimaryButton
import dev.healthlog.sync.ui.theme.RowGroup
import dev.healthlog.sync.ui.theme.SwitchRow

/**
 * The step before Health Connect's own dialog, and the only way to it: what is
 * read, where it goes, that this happens with the app closed too, and that the
 * whole history goes along. Below it the user picks from what the server
 * takes; the cycle stands apart. Only the button counts as a yes, leaving the
 * screen does not.
 *
 * [offered] are the types the server takes and the phone has, null until the
 * server has said; [problem] is why it did not. [preset] is what is switched on
 * until the user changes it.
 */
@Composable
fun DataContent(
    host: String,
    offered: List<RecordKind>?,
    preset: Set<DataGroup>,
    problem: String?,
    onContinue: (Set<DataGroup>) -> Unit,
    onRetry: () -> Unit,
    onPrivacy: () -> Unit,
) {
    // Only what was tapped: the preset may still change with what the phone answers.
    var tapped by rememberSaveable { mutableStateOf(mapOf<String, Boolean>()) }
    Page {
        PageHeader(stringResource(R.string.status_choose_data))
        HLCard {
            Text(stringResource(R.string.data_disclosure, host), style = MaterialTheme.typography.bodyLarge, color = HL.colors.textPrimary)
        }
        when {
            offered != null -> {
                val groups = offered.groupBy { it.group }.toSortedMap()
                val on = groups.keys.filter { tapped[it.name] ?: (it in preset) }.toSet()
                for (rows in groups.keys.partition { !it.sensitive }.toList().filter { it.isNotEmpty() }) {
                    RowGroup(
                        *rows.map { group ->
                            @Composable {
                                SwitchRow(
                                    stringResource(groupName(group)),
                                    group in on,
                                    { tapped = tapped + (group.name to it) },
                                    text = groups.getValue(group).mapNotNull { typeName(it.name) }.map { stringResource(it) }.joinToString(", "),
                                )
                            }
                        }.toTypedArray(),
                    )
                }
                PrimaryButton(stringResource(R.string.data_continue), { onContinue(on) }, enabled = on.isNotEmpty())
            }
            problem != null -> HLCard {
                CardTitle(stringResource(errorTitle(problem)), stringResource(pairErrorText(problem)), errorTone(problem))
                PrimaryButton(stringResource(R.string.try_again), onRetry)
            }
            else -> HLCard { CardTitle(stringResource(R.string.data_asking), stringResource(R.string.data_asking_text)) }
        }
        RowGroup({ NavRow(stringResource(R.string.privacy), onPrivacy) })
    }
}

@StringRes
private fun groupName(group: DataGroup): Int = when (group) {
    DataGroup.ACTIVITY -> R.string.group_activity
    DataGroup.BODY -> R.string.group_body
    DataGroup.SLEEP -> R.string.group_sleep
    DataGroup.NUTRITION -> R.string.group_nutrition
    DataGroup.CYCLE -> R.string.group_cycle
}
