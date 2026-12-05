package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBackend
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleContourStatus
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Composable
internal fun BubbleZoomOptions(
    preferences: ReaderPreferences,
    prepared: Boolean,
    missingContours: Boolean,
    contourStatus: BubbleContourStatus?,
) {
    val backend by preferences.bubbleBackend.collectAsState()
    val mode by preferences.bubblePreparation.collectAsState()
    val level by preferences.bubbleZoomLevel.collectAsState()
    val contourAi by preferences.bubbleContourAi.collectAsState()

    if (prepared) {
        Text(
            text = stringResource(MR.strings.reader_bubble_prepared),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    }
    if (!prepared || (contourAi && missingContours)) {
        SettingsChipRow(MR.strings.reader_bubble_engine) {
            BubbleBackend.entries.forEach { candidate ->
                FilterChip(
                    selected = backend == candidate,
                    onClick = { preferences.bubbleBackend.set(candidate) },
                    label = {
                        Text(
                            stringResource(
                                if (candidate == BubbleBackend.LOCAL_GPU) {
                                    MR.strings.reader_bubble_switch_gpu
                                } else {
                                    MR.strings.reader_bubble_switch_pc
                                },
                            ),
                        )
                    },
                )
            }
        }
    }
    if (!prepared) {
        SettingsChipRow(MR.strings.reader_bubble_processing) {
            ReaderPreferences.BubblePreparation.entries.forEach { candidate ->
                FilterChip(
                    selected = mode == candidate,
                    onClick = { preferences.bubblePreparation.set(candidate) },
                    label = {
                        Text(
                            when (val pages = candidate.pages) {
                                null -> stringResource(MR.strings.reader_bubble_processing_chapter)
                                0 -> stringResource(MR.strings.reader_bubble_processing_off)
                                else -> stringResource(MR.strings.reader_bubble_processing_pages, pages)
                            },
                        )
                    },
                )
            }
        }
    }
    SettingsChipRow(MR.strings.reader_bubble_zoom_level) {
        ReaderPreferences.BubbleZoomLevel.entries.forEach { candidate ->
            FilterChip(
                selected = level == candidate,
                onClick = { preferences.bubbleZoomLevel.set(candidate) },
                label = { Text(stringResource(candidate.titleRes)) },
            )
        }
    }
    BubbleContourSwitch(
        checked = contourAi,
        offline = false,
        onChange = { preferences.bubbleContourAi.set(it) },
    )
    if (contourAi && contourStatus != null) {
        val status = when (contourStatus) {
            BubbleContourStatus.PREPARING -> MR.strings.reader_bubble_contour_preparing
            BubbleContourStatus.APPLIED -> MR.strings.reader_bubble_contour_applied
            BubbleContourStatus.STANDARD -> MR.strings.reader_bubble_contour_standard
            BubbleContourStatus.UNAVAILABLE -> MR.strings.reader_bubble_contour_unavailable
        }
        Text(stringResource(status), style = MaterialTheme.typography.bodySmall)
    }
}

@Composable
internal fun BubbleContourSwitch(checked: Boolean, offline: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .toggleable(checked, role = Role.Switch, onValueChange = onChange)
            .padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                stringResource(
                    if (offline) MR.strings.reader_bubble_contour_offline else MR.strings.reader_bubble_contour_ai,
                ),
            )
            Text(
                stringResource(MR.strings.reader_bubble_contour_description),
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(checked = checked, onCheckedChange = null)
    }
}

@Composable
internal fun BubbleZoomSetupDialog(
    preferences: ReaderPreferences,
    prepared: Boolean,
    missingContours: Boolean,
    enabled: Boolean,
    contourStatus: BubbleContourStatus?,
    onDismiss: () -> Unit,
    onEnable: () -> Unit,
    onDisable: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.reader_bubble_zoom)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                BubbleZoomOptions(preferences, prepared, missingContours, contourStatus)
            }
        },
        confirmButton = {
            TextButton(onClick = onEnable) {
                Text(stringResource(if (enabled) MR.strings.action_ok else MR.strings.reader_bubble_enable))
            }
        },
        dismissButton = {
            TextButton(onClick = if (enabled) onDisable else onDismiss) {
                Text(stringResource(if (enabled) MR.strings.reader_bubble_disable else MR.strings.action_cancel))
            }
        },
    )
}
