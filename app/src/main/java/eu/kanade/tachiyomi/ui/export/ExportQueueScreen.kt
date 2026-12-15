package eu.kanade.tachiyomi.ui.export

import android.app.Activity
import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.nooir.bridge.ExportFormat
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.ui.download.rememberDownloadNotificationPermission
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.launch
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.Folder
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class ExportQueueScreen(internal val requestedSave: Int? = null) : Screen() {
    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val export = context.appGraph.backgroundEreaderExport
        val state by export.state.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()
        val requestNotifications = rememberDownloadNotificationPermission()
        var saveSession by rememberSaveable { mutableStateOf<Int?>(null) }
        var discardSession by rememberSaveable { mutableStateOf<Int?>(null) }
        val savePicker = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            val session = saveSession
            saveSession = null
            val file = result.data?.data
            val pending = export.state.value.pending.firstOrNull { it.session == session }
            if (result.resultCode == Activity.RESULT_OK && file != null && pending != null) {
                if (export.saveFile(pending.session, file)) requestNotifications()
            }
        }
        val saving = (listOfNotNull(state.active) + state.waiting).mapNotNullTo(hashSetOf()) { it.sourceSession }
        val ready = state.pending.filter { it.session !in saving }
        val recent = state.finished.filter {
            it.outcome != BackgroundExportOutcome.READY &&
                it.entry.session !in saving && state.pending.none { pending -> pending.session == it.entry.session }
        }
        val orderedReady = remember(ready, requestedSave) { ready.sortedBy { it.session != requestedSave } }
        LaunchedEffect(requestedSave) {
            requestedSave?.let(export::clearSaveRequest)
        }
        Scaffold(
            topBar = { behavior ->
                AppBar(
                    title = stringResource(MR.strings.reader_export_queue),
                    navigateUp = navigator::pop,
                    scrollBehavior = behavior,
                )
            },
        ) { padding ->
            if (state.active == null && state.waiting.isEmpty() && ready.isEmpty() && recent.isEmpty()) {
                Box(Modifier.fillMaxSize().padding(padding).padding(24.dp), contentAlignment = Alignment.Center) {
                    Text(
                        stringResource(MR.strings.reader_export_queue_empty),
                        style = MaterialTheme.typography.bodyLarge,
                    )
                }
            } else {
                LazyColumn(contentPadding = padding) {
                    state.active?.let { active ->
                        item("active-heading") { QueueSection(stringResource(MR.strings.reader_export_queue_active)) }
                        item("active") {
                            QueueSeries(
                                active.title,
                                active.location,
                                active.format,
                                active.chapters,
                                active.onPc,
                                active.manga,
                            ) {
                                ExportProgress(state)
                                TextButton(enabled = !state.stopping, onClick = { export.cancel(active.session) }) {
                                    Text(stringResource(MR.strings.action_cancel))
                                }
                            }
                        }
                    }
                    if (state.waiting.isNotEmpty()) {
                        item("waiting-heading") { QueueSection(stringResource(MR.strings.reader_export_queue_waiting)) }
                        items(state.waiting, key = { "waiting-" + it.session }) { entry ->
                            QueueSeries(
                                entry.title,
                                entry.location,
                                entry.format,
                                entry.chapters,
                                entry.onPc,
                                entry.manga,
                            ) {
                                TextButton(onClick = { export.cancel(entry.session) }) {
                                    Text(stringResource(MR.strings.reader_export_queue_remove))
                                }
                            }
                        }
                    }
                    if (orderedReady.isNotEmpty()) {
                        item("ready-heading") { QueueSection(stringResource(MR.strings.reader_export_pending_title)) }
                        items(orderedReady, key = { "ready-" + it.session }) { pending ->
                            QueueSeries(
                                pending.title,
                                pending.location,
                                pending.format,
                                pending.chapters,
                                pending.remote != null,
                            ) {
                                if (pending.filename != pending.title) {
                                    Text(pending.filename, style = MaterialTheme.typography.bodySmall)
                                }
                                if (pending.skippedCrop) Text(stringResource(MR.strings.reader_export_crop_skipped))
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    FilledTonalButton(enabled = saveSession == null, onClick = {
                                        saveSession = pending.session
                                        export.clearSaveRequest(pending.session)
                                        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                                            .setType(pending.format.mime).addCategory(Intent.CATEGORY_OPENABLE)
                                            .putExtra(Intent.EXTRA_TITLE, pending.filename)
                                        try {
                                            savePicker.launch(intent)
                                        } catch (_: Exception) {
                                            saveSession = null
                                            context.toast(MR.strings.reader_export_save_failed)
                                        }
                                    }) { Text(stringResource(MR.strings.reader_export_background_choose)) }
                                    pending.result?.file?.let { file ->
                                        TextButton(onClick = {
                                            context.startActivity(
                                                file.getUriCompat(context).toShareIntent(context, pending.format.mime),
                                            )
                                        }) { Text(stringResource(MR.strings.action_share)) }
                                    }
                                    TextButton(onClick = { discardSession = pending.session }) {
                                        Text(stringResource(MR.strings.reader_export_queue_discard))
                                    }
                                }
                            }
                        }
                    }
                    if (recent.isNotEmpty()) {
                        item("recent-heading") {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                modifier = Modifier.fillMaxWidth().padding(end = 16.dp),
                            ) {
                                Box(Modifier.weight(1f)) {
                                    QueueSection(stringResource(MR.strings.reader_export_queue_recent))
                                }
                                TextButton(onClick = export::clearFinished) {
                                    Text(stringResource(MR.strings.reader_export_queue_clear))
                                }
                            }
                        }
                        items(recent, key = { "finished-" + it.entry.session }) { result ->
                            val entry = result.entry
                            QueueSeries(
                                entry.title,
                                entry.location,
                                entry.format,
                                entry.chapters,
                                entry.onPc,
                                entry.manga,
                            ) {
                                Text(
                                    stringResource(result.outcome.message),
                                    style = MaterialTheme.typography.bodyMedium,
                                )
                            }
                        }
                    }
                }
            }
        }
        ready.firstOrNull { it.session == discardSession }?.let { pending ->
            AlertDialog(
                onDismissRequest = { discardSession = null },
                title = { Text(stringResource(MR.strings.reader_export_pending_discard)) },
                text = { Text(stringResource(MR.strings.reader_export_pending_discard_confirm, pending.filename)) },
                confirmButton = {
                    TextButton(onClick = {
                        discardSession = null
                        scope.launch {
                            if (!export.discardPending(
                                    pending.session,
                                )
                            ) {
                                context.toast(MR.strings.reader_export_pending_discard_failed)
                            }
                        }
                    }) { Text(stringResource(MR.strings.reader_export_queue_discard)) }
                },
                dismissButton = {
                    TextButton(onClick = { discardSession = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }
}

@Composable
private fun QueueSection(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleSmall,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier.padding(start = 20.dp, top = 20.dp, bottom = 8.dp),
    )
}

@Composable
private fun QueueSeries(
    title: String,
    location: ExportScreenLocation,
    format: ExportFormat?,
    chapters: Int,
    onPc: Boolean,
    manga: Manga? = null,
    content: @Composable () -> Unit,
) {
    val graph = LocalContext.current.appGraph
    var loadedCover by remember(location.mangaId) { mutableStateOf<Manga?>(null) }
    LaunchedEffect(location.mangaId, manga) {
        if (manga == null) loadedCover = location.mangaId?.let { graph.getManga.await(it) }
    }
    val cover = manga ?: loadedCover
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        if (cover != null) {
            MangaCover.Book(cover, Modifier.width(52.dp))
        } else {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.width(52.dp).height(74.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(MaterialSymbols.Rounded.Folder, null, Modifier.size(24.dp))
                }
            }
        }
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            val details = listOfNotNull(
                format?.let { exportFormatLabel(it) },
                stringResource(if (onPc) MR.strings.reader_export_queue_pc else MR.strings.reader_export_queue_device),
                if (location.mangaId != null) {
                    stringResource(
                        if (location.initialSource ==
                            ChapterExportSource.AI
                        ) {
                            MR.strings.reader_export_ai
                        } else {
                            MR.strings.reader_export_original
                        },
                    )
                } else {
                    null
                },
                if (chapters > 0) stringResource(MR.strings.reader_export_queue_chapters, chapters) else null,
            )
            Text(
                details.joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            content()
        }
    }
    HorizontalDivider(Modifier.padding(start = 86.dp, end = 20.dp), color = MaterialTheme.colorScheme.outlineVariant)
}
