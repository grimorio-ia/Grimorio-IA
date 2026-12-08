package eu.kanade.presentation.more.settings.widget

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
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
import eu.kanade.tachiyomi.data.updater.AppUpdateChannel
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun FirstUpdateChannelDialog(initialChannel: AppUpdateChannel, onSave: (AppUpdateChannel) -> Unit) {
    var selectedChannel by rememberSaveable { mutableStateOf(initialChannel) }
    val keepInitialChannel = { onSave(initialChannel) }

    AlertDialog(
        onDismissRequest = keepInitialChannel,
        title = { Text(stringResource(MR.strings.app_update_channel)) },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Column(
                    modifier = Modifier.selectableGroup(),
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    DialogRow(
                        label = stringResource(MR.strings.app_update_stable),
                        isSelected = selectedChannel == AppUpdateChannel.Stable,
                        onSelected = { selectedChannel = AppUpdateChannel.Stable },
                        supportingText = stringResource(MR.strings.app_update_stable_description),
                    )
                    DialogRow(
                        label = stringResource(MR.strings.app_update_nightly),
                        isSelected = selectedChannel == AppUpdateChannel.Nightly,
                        onSelected = { selectedChannel = AppUpdateChannel.Nightly },
                        supportingText = stringResource(MR.strings.app_update_nightly_description),
                    )
                }
                Text(
                    stringResource(
                        MR.strings.app_update_channel_change_hint,
                        stringResource(MR.strings.label_more),
                        stringResource(MR.strings.label_settings),
                        stringResource(MR.strings.pref_category_about),
                        stringResource(MR.strings.app_update_channel),
                    ),
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(selectedChannel) }) {
                Text(stringResource(MR.strings.action_save))
            }
        },
        dismissButton = {
            TextButton(onClick = keepInitialChannel) {
                Text(stringResource(MR.strings.action_not_now))
            }
        },
    )
}
