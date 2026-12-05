package eu.kanade.presentation.reader.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun ReaderAiSetupDialog(
    preferences: ReaderPreferences,
    enabled: Boolean,
    onDismiss: () -> Unit,
    onApply: (settingsChanged: Boolean) -> Unit,
    onDisable: () -> Unit,
) {
    var backend by rememberSaveable { mutableStateOf(preferences.selectedAiBackendMode()) }
    var localMode by rememberSaveable { mutableStateOf(preferences.localAiPrefetchMode.get()) }
    var remoteMode by rememberSaveable { mutableStateOf(preferences.remoteAiBatchMode.get()) }
    var remoteModel by rememberSaveable { mutableStateOf(preferences.remoteAiModel.get()) }
    var remoteChapterMode by rememberSaveable { mutableStateOf(preferences.remoteAiChapterMode().get()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.pref_reader_upscale_x2)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                AiBackendSelector(backend, onModeSelected = { backend = it })
                if (backend == ReaderPreferences.AiBackendMode.GPU) {
                    LocalAiPrefetchSelector(localMode) { localMode = it }
                } else {
                    RemoteAiModelSelector(remoteModel) { remoteModel = it }
                    RemoteAiBatchSelector(remoteMode) { remoteMode = it }
                    if (remoteMode.shouldStreamWholeChapter) {
                        AiChapterModeSelector(remoteChapterMode) { remoteChapterMode = it }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val backendChanged = preferences.selectedAiBackendMode() != backend
                val modeChanged = if (backend == ReaderPreferences.AiBackendMode.GPU) {
                    localMode != preferences.localAiPrefetchMode.get()
                } else {
                    val chapterModeChanged = remoteMode.shouldStreamWholeChapter &&
                        remoteChapterMode != preferences.remoteAiChapterMode().get()
                    remoteModel != preferences.remoteAiModel.get() ||
                        remoteMode != preferences.remoteAiBatchMode.get() ||
                        chapterModeChanged
                }
                preferences.setSelectedAiBackendMode(backend)
                if (backend == ReaderPreferences.AiBackendMode.GPU) {
                    preferences.localAiPrefetchMode.set(localMode)
                } else {
                    preferences.remoteAiModel.set(remoteModel)
                    preferences.remoteAiBatchMode.set(remoteMode)
                    if (remoteMode.shouldStreamWholeChapter) {
                        preferences.remoteAiChapterMode().set(remoteChapterMode)
                    }
                }
                onApply(backendChanged || modeChanged)
            }) {
                Text(stringResource(if (enabled) MR.strings.action_ok else MR.strings.reader_ai_setup_activate))
            }
        },
        dismissButton = {
            TextButton(onClick = if (enabled) onDisable else onDismiss) {
                Text(stringResource(if (enabled) MR.strings.action_disable else MR.strings.action_cancel))
            }
        },
    )
}
