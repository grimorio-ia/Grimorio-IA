package eu.kanade.tachiyomi.ui.export

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun BackgroundExportPanel(
    work: BackgroundExportState,
    canSave: Boolean,
    onCancel: () -> Unit,
    onSave: () -> Unit,
    onShare: (PreparedBackgroundExport) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        val progress = work.progress
        if (progress != null) {
            val status = when {
                work.stopping -> stringResource(MR.strings.reader_export_save_cancelling)
                progress.phase == BackgroundExportPhase.COPYING ->
                    stringResource(MR.strings.reader_export_save_copying, progress.completed)
                progress.phase == BackgroundExportPhase.VERIFYING ->
                    stringResource(MR.strings.reader_export_save_verifying, progress.completed)
                progress.phase == BackgroundExportPhase.EXPORTING_CHAPTERS ->
                    stringResource(MR.strings.reader_export_chapters_verified, progress.completed, progress.total)
                else -> stringResource(MR.strings.reader_export_progress, progress.completed, progress.total)
            }
            Text(status)
            if (work.foregroundUnavailable) {
                Text(stringResource(MR.strings.reader_export_background_keep_open))
            }
            if (progress.total > 0) {
                val done = if (progress.phase == BackgroundExportPhase.PREPARING) {
                    (progress.completed - 1).coerceAtLeast(0)
                } else {
                    progress.completed
                }
                LinearProgressIndicator(
                    progress = { (done.toFloat() / progress.total).coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(Modifier.fillMaxWidth())
            }
            TextButton(onClick = onCancel, enabled = !work.stopping) {
                Text(stringResource(MR.strings.action_cancel))
            }
        } else {
            work.outcome?.let { Text(stringResource(it.message)) }
            work.verifiedChapters?.let { verified ->
                work.filename?.let { Text(it) }
                Text(stringResource(MR.strings.reader_export_chapters_verified, verified.completed, verified.total))
                if (work.skippedChapterMarginCrop) Text(stringResource(MR.strings.reader_export_crop_skipped))
            }
            work.prepared?.let { prepared ->
                Text(prepared.result.file.name)
                if (prepared.result.skippedMarginCrop) Text(stringResource(MR.strings.reader_export_crop_skipped))
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Button(enabled = canSave, onClick = onSave) {
                        Text(stringResource(MR.strings.reader_export_background_choose))
                    }
                    TextButton(enabled = canSave, onClick = { onShare(prepared) }) {
                        Text(stringResource(MR.strings.action_share))
                    }
                }
            }
        }
    }
}
