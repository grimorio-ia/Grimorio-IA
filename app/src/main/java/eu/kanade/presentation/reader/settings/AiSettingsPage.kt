package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReaderSettingsViewModel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.CheckboxItem
import tachiyomi.presentation.core.components.SettingsChipRow
import tachiyomi.presentation.core.components.TextItem
import tachiyomi.presentation.core.i18n.stringResource
import tachiyomi.presentation.core.util.collectAsState

@Composable
internal fun ColumnScope.AiPage(viewModel: ReaderSettingsViewModel) {
    val upscaleEnabled by viewModel.preferences.upscalePagesX2.collectAsState()
    val rawAiBackendMode by viewModel.preferences.aiBackendMode.collectAsState()
    val remoteAiBaseUrl by viewModel.preferences.remoteAiBaseUrl.collectAsState()
    val remoteAiDiscoveredBaseUrl by viewModel.preferences.remoteAiDiscoveredBaseUrl.collectAsState()
    val remoteAiToken by viewModel.preferences.remoteAiToken.collectAsState()
    val remoteAiModel by viewModel.preferences.remoteAiModel.collectAsState()
    val remoteAiBatchMode by viewModel.preferences.remoteAiBatchMode.collectAsState()
    val remoteAiChapterMode by viewModel.preferences.remoteAiChapterMode().collectAsState()
    val remoteAiDirectDownload by viewModel.preferences.remoteAiDirectDownload.collectAsState()
    val remoteAiInternetAccess by viewModel.preferences.remoteAiInternetAccess.collectAsState()
    val localAiPrefetchMode by viewModel.preferences.localAiPrefetchMode.collectAsState()
    val bubbleZoomLevel by viewModel.preferences.bubbleZoomLevel.collectAsState()
    val internetStatus = rememberRemoteAiInternetStatus(viewModel.preferences)
    val aiBackendMode = ReaderPreferences.normalizeAiBackendMode(rawAiBackendMode)
    val remoteAiStatus = remoteAiServerStatusText(
        manualUrl = remoteAiBaseUrl,
        discoveredUrl = remoteAiDiscoveredBaseUrl,
    )

    LaunchedEffect(rawAiBackendMode) {
        viewModel.preferences.migrateLegacyAiBackendMode()
    }

    CheckboxItem(
        label = stringResource(MR.strings.pref_reader_upscale_x2),
        checked = upscaleEnabled,
        onClick = { viewModel.setUpscaleEnabled(!upscaleEnabled) },
    )

    SettingsChipRow(MR.strings.reader_bubble_zoom_level) {
        ReaderPreferences.BubbleZoomLevel.entries.forEach { level ->
            FilterChip(
                selected = bubbleZoomLevel == level,
                onClick = { viewModel.preferences.bubbleZoomLevel.set(level) },
                label = { Text(stringResource(level.titleRes)) },
            )
        }
    }

    AiBackendSelector(
        selectedMode = aiBackendMode,
        onModeSelected = viewModel::setAiBackendMode,
    )

    if (aiBackendMode == ReaderPreferences.AiBackendMode.GPU) {
        LocalAiPrefetchSelector(localAiPrefetchMode, viewModel::setLocalAiPrefetchMode)
    }

    if (aiBackendMode == ReaderPreferences.AiBackendMode.REMOTE) {
        SettingsChipRow(MR.strings.pref_reader_ai_remote_model) {
            ReaderPreferences.RemoteAiModel.entries.forEach { model ->
                FilterChip(
                    selected = remoteAiModel == model,
                    onClick = { viewModel.setRemoteAiModel(model) },
                    label = { Text(stringResource(model.titleRes)) },
                )
            }
        }
        AiTargetWidthSettings(
            preferences = viewModel.preferences,
            onWidthChanged = viewModel::setRemoteAiTargetWidth,
        )
        RemoteAiBatchSelector(remoteAiBatchMode, viewModel::setRemoteAiBatchMode)
        if (remoteAiBatchMode.shouldStreamWholeChapter) {
            AiChapterModeSelector(
                selectedMode = remoteAiChapterMode,
                onModeSelected = viewModel::setRemoteAiChapterMode,
            )
        }
        CheckboxItem(
            label = stringResource(MR.strings.pref_reader_ai_remote_direct_download),
            checked = remoteAiDirectDownload,
            onClick = { viewModel.preferences.remoteAiDirectDownload.set(!remoteAiDirectDownload) },
        )
        CheckboxItem(
            label = stringResource(MR.strings.pref_reader_ai_internet_access),
            checked = remoteAiInternetAccess,
            onClick = { viewModel.preferences.remoteAiInternetAccess.set(!remoteAiInternetAccess) },
        )
        internetStatus?.let { Text(it) }
        TextItem(
            label = stringResource(MR.strings.pref_reader_ai_remote_url),
            value = remoteAiBaseUrl,
            onChange = viewModel.preferences.remoteAiBaseUrl::set,
        )
        remoteAiStatus?.let { Text(it) }
        TextItem(
            label = stringResource(MR.strings.pref_reader_ai_remote_token),
            value = remoteAiToken,
            onChange = viewModel.preferences.remoteAiToken::set,
        )
    }
}

@Composable
internal fun LocalAiPrefetchSelector(
    selected: ReaderPreferences.LocalAiPrefetchMode,
    onModeSelected: (ReaderPreferences.LocalAiPrefetchMode) -> Unit,
) {
    var confirmContinuous by rememberSaveable { mutableStateOf(false) }
    SettingsChipRow(MR.strings.reader_ai_local_prefetch) {
        ReaderPreferences.LocalAiPrefetchMode.entries.forEach { mode ->
            FilterChip(
                selected = selected == mode,
                onClick = {
                    if (selected != mode && mode == ReaderPreferences.LocalAiPrefetchMode.CONTINUOUS) {
                        confirmContinuous = true
                    } else {
                        onModeSelected(mode)
                    }
                },
                label = { Text(stringResource(mode.titleRes)) },
            )
        }
    }

    if (confirmContinuous) {
        AlertDialog(
            onDismissRequest = { confirmContinuous = false },
            title = { Text(stringResource(MR.strings.reader_ai_local_continuous)) },
            text = { Text(stringResource(MR.strings.reader_ai_local_continuous_warning)) },
            confirmButton = {
                TextButton(onClick = {
                    confirmContinuous = false
                    onModeSelected(ReaderPreferences.LocalAiPrefetchMode.CONTINUOUS)
                }) { Text(stringResource(MR.strings.action_ok)) }
            },
            dismissButton = {
                TextButton(onClick = { confirmContinuous = false }) {
                    Text(stringResource(MR.strings.action_cancel))
                }
            },
        )
    }
}

@Composable
internal fun RemoteAiBatchSelector(
    selected: ReaderPreferences.RemoteAiBatchMode,
    onModeSelected: (ReaderPreferences.RemoteAiBatchMode) -> Unit,
) {
    SettingsChipRow(MR.strings.pref_reader_ai_remote_batch_mode) {
        ReaderPreferences.RemoteAiBatchMode.entries.forEach { mode ->
            FilterChip(
                selected = selected == mode,
                onClick = { onModeSelected(mode) },
                label = { Text(stringResource(mode.titleRes)) },
            )
        }
    }
}
