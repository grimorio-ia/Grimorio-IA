package eu.kanade.tachiyomi.ui.download

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.components.DropdownMenu
import eu.kanade.presentation.download.CancelQueuedWorkDialog
import eu.kanade.presentation.download.QueuedWorkHeader
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.download.ai.AiDownloadQueue
import eu.kanade.tachiyomi.data.download.ai.AiDownloadSettings
import eu.kanade.tachiyomi.data.download.ai.AiDownloadTask
import eu.kanade.tachiyomi.data.download.ai.AiOutput
import eu.kanade.tachiyomi.data.download.ai.AiStage
import eu.kanade.tachiyomi.data.download.ai.AiTaskState
import eu.kanade.tachiyomi.data.download.ai.LOCAL_GPU_SCALE
import eu.kanade.tachiyomi.data.download.ai.currentAiBatch
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.upscale.ReaderPageUpscaler
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import mihon.icons.materialsymbols.MaterialSymbols
import mihon.icons.materialsymbols.rounded.MoreVert
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.i18n.stringResource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get

@Composable
internal fun AiDownloadDialog(count: Int, onDismiss: () -> Unit, onSubmit: (AiDownloadSettings) -> Unit) {
    val preferences = remember { Injekt.get<ReaderPreferences>() }
    val gpuSupported = remember { Injekt.get<ReaderPageUpscaler>().isLocalGpuSupported() }
    var remote by remember {
        mutableStateOf(
            !gpuSupported || ReaderPreferences.normalizeAiBackendMode(preferences.aiBackendMode.get()) !=
                ReaderPreferences.AiBackendMode.GPU,
        )
    }
    var model by remember { mutableStateOf(preferences.remoteAiModel.get()) }
    val presets = listOf(1072, 1440, 2048)
    var selectedWidth by remember { mutableIntStateOf(0) }
    var widthText by remember { mutableStateOf("") }
    var selectedOutput by remember { mutableStateOf(AiOutput.JPEG) }
    var keepOriginal by remember { mutableStateOf(true) }
    var reuse by remember { mutableStateOf(true) }
    var wholeChapter by remember { mutableStateOf(false) }
    var receiveWhileProcessing by remember { mutableStateOf(false) }
    val outputFormats = if (remote) AiOutput.entries else AiOutput.localFormats
    val output = selectedOutput.takeIf { it in outputFormats } ?: AiOutput.JPEG
    val width = when {
        !remote -> 0
        selectedWidth == CUSTOM_WIDTH -> ReaderPreferences.parseAiTargetWidth(widthText)?.takeIf { it > 0 }
        else -> selectedWidth
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(MR.strings.ai_download_count, count)) },
        text = {
            Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState())) {
                AiChoice(stringResource(MR.strings.reader_ai_backend_remote), remote) { remote = true }
                if (gpuSupported) AiChoice(stringResource(MR.strings.reader_ai_backend_gpu), !remote) { remote = false }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                if (remote) {
                    ReaderPreferences.RemoteAiModel.entries.forEach { option ->
                        AiChoice(stringResource(option.titleRes), model == option) { model = option }
                    }
                    AiToggle(stringResource(MR.strings.ai_download_whole_chapter), wholeChapter) { wholeChapter = it }
                    AiToggle(stringResource(MR.strings.ai_download_receive_early), receiveWhileProcessing) {
                        receiveWhileProcessing = it
                    }
                    Text(stringResource(MR.strings.ai_width), style = MaterialTheme.typography.titleSmall)
                    AiChoice(stringResource(MR.strings.ai_native), selectedWidth == 0) { selectedWidth = 0 }
                    presets.forEach { preset ->
                        AiChoice("$preset px", selectedWidth == preset) { selectedWidth = preset }
                    }
                    AiChoice(stringResource(MR.strings.ai_custom_width), selectedWidth == CUSTOM_WIDTH) {
                        selectedWidth = CUSTOM_WIDTH
                    }
                    if (selectedWidth == CUSTOM_WIDTH) {
                        OutlinedTextField(
                            value = widthText,
                            onValueChange = { widthText = it },
                            label = { Text(stringResource(MR.strings.ai_width_range)) },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            singleLine = true,
                            isError = width == null,
                        )
                    }
                } else {
                    Text(
                        stringResource(MR.strings.ai_local_scale, LOCAL_GPU_SCALE),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                Text(
                    stringResource(MR.strings.ai_format),
                    modifier = Modifier.padding(top = 8.dp),
                    style = MaterialTheme.typography.titleSmall,
                )
                outputFormats.forEach { format ->
                    val label = when {
                        remote -> format.name
                        format == AiOutput.JPEG -> stringResource(MR.strings.ai_jpeg_smaller)
                        else -> stringResource(MR.strings.ai_png_lossless)
                    }
                    AiChoice(label, output == format) { selectedOutput = format }
                }
                HorizontalDivider(Modifier.padding(vertical = 8.dp))
                AiToggle(stringResource(MR.strings.ai_keep_originals), keepOriginal) { keepOriginal = it }
                AiToggle(stringResource(MR.strings.ai_reuse), reuse) { reuse = it }
            }
        },
        confirmButton = {
            TextButton(
                enabled = width != null,
                onClick = {
                    onSubmit(
                        AiDownloadSettings(
                            remote = remote,
                            model = model,
                            width = checkNotNull(width),
                            output = output,
                            keepOriginal = keepOriginal,
                            reuse = reuse,
                            wholeChapter = remote && wholeChapter,
                            receiveWhileProcessing = remote && receiveWhileProcessing,
                        ),
                    )
                },
            ) { Text(stringResource(MR.strings.ai_add_to_queue)) }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text(stringResource(MR.strings.action_cancel)) } },
    )
}

@Composable
private fun AiChoice(title: String, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 44.dp).selectable(selected, role = Role.RadioButton, onClick = onClick),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        RadioButton(selected = selected, onClick = null)
        Text(title)
    }
}

@Composable
private fun AiToggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(
        Modifier.fillMaxWidth().padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(title, Modifier.weight(1f))
        Switch(checked, onChange)
    }
}

internal object AiDownloadScreen : Screen() {
    @Composable
    override fun Content() {
        val queue = remember { Injekt.get<AiDownloadQueue>() }
        val tasks by queue.tasks.collectAsStateWithLifecycle()
        val progress by queue.progress.collectAsStateWithLifecycle()
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val context = LocalContext.current
        val graph = context.appGraph
        val groups = remember(tasks) { tasks.groupBy { it.mangaId }.mapValues { currentAiBatch(it.value) } }
        var expanded by rememberSaveable { mutableStateOf<Long?>(null) }
        var cancel by rememberSaveable { mutableStateOf<Long?>(null) }
        cancel?.let { mangaId ->
            val rows = groups[mangaId].orEmpty()
            if (rows.isNotEmpty()) {
                CancelQueuedWorkDialog(
                    title = rows.first().title,
                    canDelete = rows.any { it.savedFiles.isNotEmpty() },
                    onCancel = { delete ->
                        cancel = null
                        scope.launch(Dispatchers.IO) {
                            try {
                                val files = queue.cancelSeries(mangaId)
                                if (delete) graph.downloadManager.deleteQueuedFiles(files)
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: Exception) {
                                withContext(Dispatchers.Main) { context.toast(MR.strings.queued_work_delete_failed) }
                            }
                        }
                    },
                    onDismiss = { cancel = null },
                )
            }
        }
        Scaffold(
            topBar = { AppBar(title = stringResource(MR.strings.ai_download_queue), navigateUp = navigator::pop) },
        ) { padding ->
            if (tasks.isEmpty()) {
                Box(Modifier.padding(padding).fillMaxWidth().padding(16.dp)) {
                    Text(stringResource(MR.strings.ai_queue_empty))
                }
            } else {
                LazyColumn(contentPadding = padding) {
                    item { DownloadNotificationsAction() }
                    groups.forEach { (mangaId, rows) ->
                        val showDetails = expanded == mangaId
                        val completed = rows.count { it.state == AiTaskState.COMPLETE }
                        item(key = "ai-manga-$mangaId") {
                            val manga by produceState<Manga?>(null, mangaId) {
                                value = withContext(Dispatchers.IO) { graph.getManga.await(mangaId) }
                            }
                            Column(Modifier.padding(horizontal = 16.dp, vertical = 4.dp)) {
                                QueuedWorkHeader(
                                    title = rows.first().title,
                                    cover = manga,
                                    completed = completed,
                                    total = rows.size,
                                    expanded = showDetails,
                                    onClick = { expanded = if (showDetails) null else mangaId },
                                )
                                val waitingUntil = rows.mapNotNull { it.retryAt }.minOrNull()
                                if (waitingUntil != null) {
                                    ProtectedDownloadCountdown(waitingUntil)
                                } else {
                                    val limited = rows.firstOrNull {
                                        it.protectedMode && it.state == AiTaskState.PAUSED
                                    }
                                    limited?.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                }
                                if (showDetails && completed < rows.size) {
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                        if (rows.any { it.state in setOf(AiTaskState.QUEUED, AiTaskState.WAITING) }) {
                                            TextButton(onClick = {
                                                scope.launch(Dispatchers.IO) {
                                                    queue.changeSeries(
                                                        mangaId,
                                                        setOf(AiTaskState.QUEUED, AiTaskState.WAITING),
                                                        AiTaskState.PAUSED,
                                                    )
                                                }
                                            }) { Text(stringResource(MR.strings.ai_pause)) }
                                        }
                                        if (rows.any { it.state == AiTaskState.PAUSED }) {
                                            TextButton(onClick = {
                                                scope.launch(Dispatchers.IO) {
                                                    queue.changeSeries(
                                                        mangaId,
                                                        setOf(AiTaskState.PAUSED),
                                                        AiTaskState.QUEUED,
                                                    )
                                                }
                                            }) { Text(stringResource(MR.strings.ai_resume)) }
                                        }
                                        if (rows.any { it.state in setOf(AiTaskState.WAITING, AiTaskState.FAILED) }) {
                                            TextButton(onClick = {
                                                scope.launch(Dispatchers.IO) {
                                                    queue.changeSeries(
                                                        mangaId,
                                                        setOf(AiTaskState.WAITING, AiTaskState.FAILED),
                                                        AiTaskState.QUEUED,
                                                    )
                                                }
                                            }) { Text(stringResource(MR.strings.ai_retry)) }
                                        }
                                        TextButton(onClick = { cancel = mangaId }) {
                                            Text(stringResource(MR.strings.action_cancel))
                                        }
                                    }
                                }
                            }
                        }
                        if (showDetails) {
                            items(rows, key = { it.id }) { task ->
                                val active = progress?.takeIf { it.id == task.id }
                                Row(
                                    Modifier.fillMaxWidth().padding(
                                        start = 16.dp,
                                        end = 8.dp,
                                        top = 12.dp,
                                        bottom = 12.dp,
                                    ),
                                ) {
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                        Text(task.chapter, style = MaterialTheme.typography.titleSmall)
                                        Text(task.title, style = MaterialTheme.typography.bodyMedium)
                                        val settings = task.settings
                                        val profile = if (settings.remote) {
                                            val width = if (settings.width == 0) {
                                                stringResource(MR.strings.ai_native)
                                            } else {
                                                "${settings.width} px"
                                            }
                                            "${stringResource(settings.model.titleRes)} · $width"
                                        } else {
                                            stringResource(MR.strings.ai_local_profile, settings.scale)
                                        }
                                        Text(
                                            "$profile · ${settings.output.name}",
                                            style = MaterialTheme.typography.bodySmall,
                                        )
                                        Text(stringResource(active?.stage?.title() ?: task.state.title()))
                                        if (task.state == AiTaskState.COMPLETE) {
                                            Text(
                                                stringResource(
                                                    if (task.originalAvailable ==
                                                        true
                                                    ) {
                                                        MR.strings.ai_kept
                                                    } else {
                                                        MR.strings.ai_enhanced_only
                                                    },
                                                ),
                                            )
                                        }
                                        if (active != null && active.total > 0) {
                                            LinearProgressIndicator({
                                                active.done.toFloat() / active.total
                                            }, Modifier.fillMaxWidth())
                                            Text(stringResource(MR.strings.ai_page_progress, active.done, active.total))
                                        } else if (active != null) {
                                            LinearProgressIndicator(Modifier.fillMaxWidth())
                                        }
                                        task.error?.let { Text(it, style = MaterialTheme.typography.bodySmall) }
                                    }
                                    TaskMenu(
                                        task,
                                        { state -> scope.launch(Dispatchers.IO) { queue.setState(task.id, state) } },
                                        { scope.launch(Dispatchers.IO) { queue.moveUp(task.id) } },
                                        { scope.launch(Dispatchers.IO) { queue.remove(task.id) } },
                                    )
                                }
                                HorizontalDivider()
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun TaskMenu(task: AiDownloadTask, setState: (AiTaskState) -> Unit, moveUp: () -> Unit, remove: () -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    Box {
        IconButton(onClick = { expanded = true }) {
            Icon(MaterialSymbols.Rounded.MoreVert, stringResource(MR.strings.ai_task_actions))
        }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            val actions = when (task.state) {
                AiTaskState.QUEUED, AiTaskState.WAITING -> listOf(
                    MR.strings.ai_pause to { setState(AiTaskState.PAUSED) },
                    MR.strings.ai_move_up to moveUp,
                )
                AiTaskState.PAUSED -> listOf(MR.strings.ai_resume to { setState(AiTaskState.QUEUED) })
                AiTaskState.FAILED -> listOf(MR.strings.ai_retry to { setState(AiTaskState.QUEUED) })
                AiTaskState.COMPLETE -> listOf(MR.strings.ai_reprocess to { setState(AiTaskState.QUEUED) })
            } +
                (
                    (
                        if (task.state ==
                            AiTaskState.COMPLETE
                        ) {
                            MR.strings.ai_dismiss_task
                        } else {
                            MR.strings.action_cancel
                        }
                        ) to
                        remove
                    )
            actions.forEach { (label, action) ->
                DropdownMenuItem(text = { Text(stringResource(label)) }, onClick = {
                    expanded = false
                    action()
                })
            }
        }
    }
}

private fun AiStage.title() = when (this) {
    AiStage.ORIGINALS -> MR.strings.ai_stage_originals
    AiStage.PROCESSING -> MR.strings.ai_stage_processing
    AiStage.RECEIVING -> MR.strings.ai_stage_receiving
    AiStage.ARCHIVING -> MR.strings.ai_stage_archiving
    AiStage.VALIDATING -> MR.strings.ai_stage_validating
    AiStage.COMPLETE -> MR.strings.ai_offline
}

private fun AiTaskState.title() = when (this) {
    AiTaskState.QUEUED -> MR.strings.ai_waiting_queue
    AiTaskState.PAUSED -> MR.strings.ai_paused
    AiTaskState.WAITING -> MR.strings.ai_waiting_connection
    AiTaskState.FAILED -> MR.strings.ai_failed
    AiTaskState.COMPLETE -> MR.strings.ai_offline
}

private const val CUSTOM_WIDTH = -1

@Composable
private fun DownloadNotificationsAction() {
    val context = LocalContext.current
    var enabled by remember { mutableStateOf(NotificationManagerCompat.from(context).areNotificationsEnabled()) }
    LifecycleResumeEffect(context) {
        enabled = NotificationManagerCompat.from(context).areNotificationsEnabled()
        onPauseOrDispose {}
    }
    if (!enabled) {
        TextButton(onClick = {
            context.startActivity(
                Intent(
                    Settings.ACTION_APP_NOTIFICATION_SETTINGS,
                ).putExtra(Settings.EXTRA_APP_PACKAGE, context.packageName),
            )
        }) { Text(stringResource(MR.strings.download_enable_notifications)) }
    }
}
