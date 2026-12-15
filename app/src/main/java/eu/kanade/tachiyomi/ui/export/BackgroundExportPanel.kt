package eu.kanade.tachiyomi.ui.export

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource

@Composable
internal fun ExportProgress(work: BackgroundExportState) {
    val progress = work.progress ?: return
    val label = when {
        work.stopping -> stringResource(MR.strings.reader_export_save_cancelling)
        progress.phase == BackgroundExportPhase.UPLOADING ->
            stringResource(MR.strings.reader_export_companion_upload, progress.completed, progress.total)
        progress.phase == BackgroundExportPhase.COPYING ->
            stringResource(MR.strings.reader_export_save_copying, progress.completed)
        progress.phase == BackgroundExportPhase.VERIFYING ->
            stringResource(MR.strings.reader_export_save_verifying, progress.completed)
        progress.phase == BackgroundExportPhase.EXPORTING_CHAPTERS ->
            stringResource(MR.strings.reader_export_chapters_verified, progress.completed, progress.total)
        progress.total == 0 -> stringResource(MR.strings.reader_export_background_title)
        else -> stringResource(MR.strings.reader_export_progress, progress.completed, progress.total)
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, style = MaterialTheme.typography.bodyMedium)
        if (progress.total == 0) {
            LinearProgressIndicator(Modifier.fillMaxWidth())
        } else {
            val done = if (progress.phase ==
                BackgroundExportPhase.PREPARING
            ) {
                progress.completed - 1
            } else {
                progress.completed
            }
            LinearProgressIndicator(
                progress = { (done.toFloat() / progress.total).coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (work.foregroundUnavailable) {
            Text(
                stringResource(MR.strings.reader_export_background_keep_open),
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}
