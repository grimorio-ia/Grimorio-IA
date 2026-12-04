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
    onDismiss: () -> Unit,
    onActivate: () -> Unit,
) {
    var backend by rememberSaveable { mutableStateOf(preferences.selectedAiBackendMode()) }
    var localMode by rememberSaveable { mutableStateOf(preferences.localAiPrefetchMode.get()) }
    var remoteMode by rememberSaveable { mutableStateOf(preferences.remoteAiBatchMode.get()) }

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
                    RemoteAiBatchSelector(remoteMode) { remoteMode = it }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                preferences.setSelectedAiBackendMode(backend)
                if (backend == ReaderPreferences.AiBackendMode.GPU) {
                    preferences.localAiPrefetchMode.set(localMode)
                } else {
                    preferences.remoteAiBatchMode.set(remoteMode)
                }
                preferences.aiButtonSetupComplete.set(true)
                onActivate()
            }) {
                Text(stringResource(MR.strings.reader_ai_setup_activate))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) }
        },
    )
}
