package eu.kanade.presentation.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ListItem
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.DpOffset
import eu.kanade.presentation.manga.DownloadAction
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.pluralStringResource
import tachiyomi.presentation.core.i18n.stringResource

@Composable
fun DownloadDropdownMenu(
    modifier: Modifier = Modifier,
    expanded: Boolean,
    onDismissRequest: () -> Unit,
    onDownloadClicked: (DownloadAction) -> Unit,
    offset: DpOffset? = null,
    showAiActions: Boolean = false,
) {
    var pendingDownload by rememberSaveable { mutableStateOf<DownloadAction?>(null) }
    val chooseDownload: (DownloadAction) -> Unit = { action ->
        when (action) {
            DownloadAction.ALL_CHAPTERS, DownloadAction.AI_ALL_CHAPTERS -> pendingDownload = action
            else -> onDownloadClicked(action)
        }
    }
    pendingDownload?.let { action ->
        var protectedMode by rememberSaveable { mutableStateOf(true) }
        AlertDialog(
            onDismissRequest = { pendingDownload = null },
            title = {
                Text(
                    stringResource(
                        if (action == DownloadAction.AI_ALL_CHAPTERS) {
                            MR.strings.ai_download_all
                        } else {
                            MR.strings.download_all_originals
                        },
                    ),
                )
            },
            text = {
                Column {
                    Text(stringResource(MR.strings.download_all_source_limit))
                    ListItem(
                        headlineContent = { Text(stringResource(MR.strings.download_protection_title)) },
                        supportingContent = { Text(stringResource(MR.strings.download_protection_hint)) },
                        trailingContent = { Switch(checked = protectedMode, onCheckedChange = null) },
                        modifier = Modifier.toggleable(
                            value = protectedMode,
                            role = Role.Switch,
                            onValueChange = { protectedMode = it },
                        ),
                    )
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        pendingDownload = null
                        onDownloadClicked(
                            when {
                                !protectedMode -> action
                                action == DownloadAction.AI_ALL_CHAPTERS -> DownloadAction.AI_ALL_CHAPTERS_PROTECTED
                                else -> DownloadAction.ALL_CHAPTERS_PROTECTED
                            },
                        )
                    },
                ) { Text(stringResource(MR.strings.action_download)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDownload = null }) { Text(stringResource(MR.strings.action_cancel)) }
            },
        )
    }
    val content: @Composable () -> Unit = {
        DownloadDropdownMenuItems(
            onDismissRequest = onDismissRequest,
            onDownloadClicked = chooseDownload,
            showAiActions = showAiActions,
        )
    }
    if (offset != null) {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            offset = offset,
            content = { content() },
        )
    } else {
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = onDismissRequest,
            modifier = modifier,
            content = { content() },
        )
    }
}

@Composable
private fun DownloadDropdownMenuItems(
    onDismissRequest: () -> Unit,
    onDownloadClicked: (DownloadAction) -> Unit,
    showAiActions: Boolean,
) {
    val options = listOf(
        DownloadAction.NEXT_1_CHAPTER to pluralStringResource(MR.plurals.download_amount, 1, 1),
        DownloadAction.NEXT_5_CHAPTERS to pluralStringResource(MR.plurals.download_amount, 5, 5),
        DownloadAction.NEXT_10_CHAPTERS to pluralStringResource(MR.plurals.download_amount, 10, 10),
        DownloadAction.NEXT_25_CHAPTERS to pluralStringResource(MR.plurals.download_amount, 25, 25),
        DownloadAction.UNREAD_CHAPTERS to stringResource(MR.strings.download_unread),
        DownloadAction.BOOKMARKED_CHAPTERS to stringResource(MR.strings.download_bookmarked),
        DownloadAction.ALL_CHAPTERS to stringResource(MR.strings.download_all_originals),
    )

    options.map { (downloadAction, string) ->
        DropdownMenuItem(
            text = { Text(text = string) },
            onClick = {
                onDownloadClicked(downloadAction)
                onDismissRequest()
            },
        )
    }
    if (!showAiActions) return
    HorizontalDivider()
    listOf(
        DownloadAction.AI_NEXT_CHAPTERS to MR.strings.ai_download_next,
        DownloadAction.AI_UNREAD_CHAPTERS to MR.strings.ai_download_unread,
        DownloadAction.AI_ALL_CHAPTERS to MR.strings.ai_download_all,
        DownloadAction.AI_DOWNLOADED_CHAPTERS to MR.strings.ai_download_existing,
        DownloadAction.AI_QUEUE to MR.strings.ai_download_queue,
    ).forEach { (action, title) ->
        DropdownMenuItem(
            text = { Text(stringResource(title)) },
            onClick = {
                onDownloadClicked(action)
                onDismissRequest()
            },
        )
    }
}
