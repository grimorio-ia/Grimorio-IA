package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.bubble.BubbleBackend
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Composable
internal fun BubbleZoomOptions(preferences: ReaderPreferences, prepared: Boolean) {
    val backend by preferences.bubbleBackend.collectAsState()
    val mode by preferences.bubblePreparation.collectAsState()
    val level by preferences.bubbleZoomLevel.collectAsState()

    if (prepared) {
        Text(
            text = stringResource(MR.strings.reader_bubble_prepared),
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
        )
    } else {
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
}

@Composable
internal fun BubbleZoomSetupDialog(
    preferences: ReaderPreferences,
    prepared: Boolean,
    enabled: Boolean,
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
                BubbleZoomOptions(preferences, prepared)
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
