package eu.kanade.tachiyomi.ui.export

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.NooirDeviceProfiles
import dev.nooir.mangabridge.MangaConversionOptions
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.download.ai.AiTaskState
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.download.AiDownloadDialog
import eu.kanade.tachiyomi.ui.download.rememberDownloadNotificationPermission
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import mihon.app.di.appGraph
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource
import java.io.File

internal class EreaderExportScreen(
    private val mangaId: Long? = null,
    private val chapterIds: List<Long> = emptyList(),
    private val initialSource: ChapterExportSource = ChapterExportSource.ORIGINAL,
    private val nativeOnly: Boolean = false,
) : Screen() {

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val graph = context.appGraph
        val requestNotifications = rememberDownloadNotificationPermission()
        val queuedDownloads by graph.downloadManager.queueState.collectAsState()
        val aiTasks by graph.aiDownloadQueue.tasks.collectAsState()
        val prefs = remember { context.getSharedPreferences("ereader_export", 0) }
        var edition by remember { mutableStateOf(initialSource) }
        var imported by remember { mutableStateOf(emptyList<Uri>()) }
        var book by remember { mutableStateOf<ExportBook?>(null) }
        var profileId by remember { mutableStateOf(prefs.getString("profile", null)) }
        var format by remember { mutableStateOf(ExportFormat.AUTO) }
        var keepColor by remember { mutableStateOf(true) }
        var crop by remember { mutableStateOf(false) }
        var split by remember { mutableStateOf(false) }
        var webtoon by remember { mutableStateOf(false) }
        var rtl by remember { mutableStateOf(true) }
        var landscape by remember { mutableStateOf(false) }
        var panelMode by remember { mutableStateOf("OFF") }
        var includeFullPage by remember { mutableStateOf(false) }
        var dither by remember { mutableStateOf(false) }
        var allowPartial by remember(edition, imported) { mutableStateOf(false) }
        var advanced by remember { mutableStateOf(false) }
        var showMissing by remember { mutableStateOf(false) }
        var aiSetup by remember { mutableStateOf<List<Chapter>>(emptyList()) }
        var refreshAvailability by remember { mutableIntStateOf(0) }
        var picker by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(false) }
        var job by remember { mutableStateOf<Job?>(null) }
        var result by remember { mutableStateOf<Pair<File, ExportFormat>?>(null) }
        var progress by remember { mutableStateOf(0 to 0) }
        var failure by remember { mutableStateOf(false) }
        var preview by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
        DisposableEffect(preview) {
            val shown = preview
            onDispose { shown?.recycle() }
        }

        val profile = remember(profileId) {
            profileId?.let { id -> runCatching { NooirDeviceProfiles.forId(id) }.getOrNull() }
        }
        val resolved = profile?.let { runCatching { format.resolved(it.id) }.getOrNull() }
        val archiveFormats = setOf(ExportFormat.CBZ, ExportFormat.EPUB, ExportFormat.EPUB2)
        val canUseColor = profile?.grayscaleOnly == false && resolved in archiveFormats
        val options = MangaConversionOptions(
            layout = if (webtoon) "WEBTOON" else "AUTO",
            cropWhiteMargins = crop,
            splitSpreads = split,
            rightToLeft = rtl,
            orientation = if (landscape) "LANDSCAPE" else "PORTRAIT",
            epubColor = canUseColor && keepColor,
            includeCover = false,
            panelMode = panelMode,
            showFullPageBeforeSplits = includeFullPage,
            keepChapterFirstPageWhole = false,
            dither = dither,
        )
        val uiError = stringResource(MR.strings.reader_export_failed)
        val saved = stringResource(MR.strings.reader_export_saved)
        val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
            if (files.isNotEmpty()) {
                book = null
                imported = files
            }
        }
        val saveLauncher = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument(result?.second?.mime ?: "application/octet-stream"),
        ) { uri ->
            val file = result?.first
            if (uri != null && file != null) {
                scope.launch {
                    try {
                        withContext(Dispatchers.IO) {
                            checkNotNull(context.contentResolver.openOutputStream(uri, "w")).use { output ->
                                file.inputStream().use { it.copyToChecked(output, { ensureActive() }) }
                            }
                        }
                        context.toast(saved)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        context.toast(uiError)
                    }
                }
            }
        }
        val folderFailure = stringResource(MR.strings.reader_export_save_folder_failed)
        val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            val chosen = book
            if (uri != null && chosen != null && job == null) {
                val source = edition
                progress = 0 to chosen.chapters.size
                job = scope.launch {
                    try {
                        saveDownloadedSeries(context, chosen, source, chapterIds, uri) { current, total ->
                            progress =
                                current to total
                        }
                        context.toast(saved)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (_: Exception) {
                        context.toast(folderFailure)
                    } finally {
                        job = null
                    }
                }
            }
        }
        val terminalAi = aiTasks.filter { it.mangaId == mangaId && it.state == AiTaskState.COMPLETE }.map { it.id }
        val normalQueueIds = queuedDownloads.filter { it.manga.id == mangaId }.map { it.chapter.id }
        LaunchedEffect(mangaId, edition) {
            if (mangaId != null && edition == ChapterExportSource.ORIGINAL) {
                graph.downloadManager.statusFlow().collect { item ->
                    if (item.manga.id == mangaId &&
                        (item.status == Download.State.DOWNLOADED || item.status == Download.State.ERROR)
                    ) {
                        refreshAvailability++
                    }
                }
            }
        }
        LaunchedEffect(mangaId, edition, imported, refreshAvailability, terminalAi, normalQueueIds) {
            failure = false
            loading = book == null && (mangaId != null || imported.isNotEmpty())
            try {
                val updated = when {
                    mangaId != null -> loadExportBook(context, mangaId, chapterIds, edition)
                    imported.isNotEmpty() -> loadImportedExport(context, imported)
                    else -> null
                }
                if (updated != book) {
                    result = null
                    book = updated
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            } finally {
                loading = false
            }
        }
        LaunchedEffect(
            profileId, format, keepColor, crop, split, webtoon, rtl, landscape, panelMode, includeFullPage, dither,
        ) {
            result = null
            preview = null
        }

        fun choose(device: String) {
            profileId = device
            prefs.edit().putString("profile", device).apply()
            if (!NooirDeviceProfiles.forId(device).accepts(format)) format = ExportFormat.AUTO
            result = null
        }

        Scaffold(
            topBar = { scrollBehavior ->
                AppBar(
                    title = stringResource(
                        if (nativeOnly) MR.strings.reader_export_save_series else MR.strings.reader_export,
                    ),
                    navigateUp = navigator::pop,
                    scrollBehavior = scrollBehavior,
                )
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.padding(horizontal = 16.dp),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                item {
                    if (mangaId == null) {
                        TextButton(onClick = { fileLauncher.launch(arrayOf("*/*")) }, enabled = job == null) {
                            Text(stringResource(MR.strings.reader_export_import))
                        }
                    } else {
                        Text(
                            stringResource(MR.strings.reader_export_edition),
                            style = MaterialTheme.typography.labelLarge,
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            ChapterExportSource.entries.forEach { source ->
                                FilterChip(
                                    selected = edition == source,
                                    enabled = job == null,
                                    onClick = {
                                        if (edition != source) {
                                            book = null
                                            edition = source
                                        }
                                    },
                                    label = {
                                        Text(
                                            stringResource(
                                                if (source ==
                                                    ChapterExportSource.ORIGINAL
                                                ) {
                                                    MR.strings.reader_export_original
                                                } else {
                                                    MR.strings.reader_export_ai
                                                },
                                            ),
                                        )
                                    },
                                )
                            }
                        }
                    }
                    if (loading) LinearProgressIndicator(Modifier.fillMaxWidth())
                    book?.let { selected ->
                        val ready = selected.chapters.size
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.padding(vertical = 8.dp),
                        ) {
                            selected.manga?.let { manga -> MangaCover.Book(manga, Modifier.width(48.dp)) }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(selected.metadata.title, style = MaterialTheme.typography.titleLarge)
                                Text(
                                    stringResource(
                                        MR.strings.reader_export_chapters_ready,
                                        ready,
                                        ready + selected.missing.size,
                                    ),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        if (selected.missing.isNotEmpty()) {
                            val pendingIds = if (edition == ChapterExportSource.ORIGINAL) {
                                queuedDownloads.filter {
                                    it.status == Download.State.QUEUE || it.status == Download.State.DOWNLOADING
                                }.mapTo(hashSetOf()) { it.chapter.id }
                            } else {
                                aiTasks.filter {
                                    it.state in listOf(AiTaskState.QUEUED, AiTaskState.WAITING, AiTaskState.PAUSED)
                                }.mapTo(hashSetOf()) { it.chapterId }
                            }
                            val toQueue = selected.missing.filterNot { it.id in pendingIds }
                            Surface(
                                shape = MaterialTheme.shapes.medium,
                                color = MaterialTheme.colorScheme.secondaryContainer,
                                contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                            ) {
                                Column(Modifier.fillMaxWidth().padding(14.dp)) {
                                    Text(
                                        stringResource(MR.strings.reader_export_missing_count, selected.missing.size),
                                        style = MaterialTheme.typography.titleSmall,
                                    )
                                    if (toQueue.size != selected.missing.size) {
                                        Text(stringResource(MR.strings.reader_export_download_pending))
                                    }
                                    TextButton(onClick = { showMissing = true }) {
                                        Text(stringResource(MR.strings.reader_export_show_missing))
                                    }
                                    if (toQueue.isNotEmpty() && selected.manga != null) {
                                        Button(
                                            enabled = job == null,
                                            onClick = {
                                                if (edition == ChapterExportSource.AI) {
                                                    aiSetup = toQueue
                                                } else {
                                                    requestNotifications()
                                                    scope.launch {
                                                        graph.downloadManager.downloadChapters(selected.manga, toQueue)
                                                        graph.downloadManager.startDownloads()
                                                    }
                                                }
                                            },
                                        ) {
                                            val action = if (edition == ChapterExportSource.ORIGINAL) {
                                                MR.strings.reader_export_download_missing
                                            } else {
                                                MR.strings.reader_export_prepare_missing
                                            }
                                            Text(stringResource(action, toQueue.size))
                                        }
                                    }
                                    if (ready > 0) {
                                        ExportToggle(
                                            stringResource(MR.strings.reader_export_available_only),
                                            allowPartial,
                                            job == null,
                                        ) { allowPartial = it }
                                    }
                                }
                            }
                        }
                    }
                }
                if (nativeOnly) {
                    item {
                        val selected = book
                        if (job != null) {
                            LinearProgressIndicator(Modifier.fillMaxWidth())
                            Text(stringResource(MR.strings.reader_export_progress, progress.first, progress.second))
                            TextButton(onClick = { job?.cancel() }) { Text(stringResource(MR.strings.action_cancel)) }
                        } else {
                            Button(
                                onClick = { folderLauncher.launch(null) },
                                enabled =
                                selected?.chapters?.isNotEmpty() == true &&
                                    (selected.missing.isEmpty() || allowPartial),
                            ) { Text(stringResource(MR.strings.reader_export_save_series)) }
                        }
                        if (failure) Text(uiError)
                    }
                    return@LazyColumn
                }
                item {
                    Text(
                        stringResource(MR.strings.reader_export_device_details),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    TextButton(onClick = { picker = true }, enabled = job == null) {
                        Text(profile?.name ?: stringResource(MR.strings.reader_export_device))
                    }
                    profile ?: return@item
                    Text(stringResource(MR.strings.reader_export_dimensions, profile.width, profile.height))
                    resolved?.let { Text(exportFormatLabel(it), style = MaterialTheme.typography.labelLarge) }
                    val colorWidth = profile.colorWidth
                    val colorHeight = profile.colorHeight
                    if (colorWidth != null && colorHeight != null) {
                        Text(stringResource(MR.strings.reader_export_effective_color, colorWidth, colorHeight))
                    }
                    val hardware = NooirDeviceProfiles.stockId(profile.id)
                    if (NooirDeviceProfiles.supportsFirmwareChoice(hardware)) {
                        ExportToggle(
                            text = "CrossPoint",
                            checked = NooirDeviceProfiles.isCrossPoint(profile.id),
                            enabled = job == null,
                        ) { checked ->
                            choose(if (checked) NooirDeviceProfiles.crossPointId(hardware) else hardware)
                        }
                    }
                }
                if (profile == null) {
                    if (failure) item { Text(uiError) }
                    return@LazyColumn
                }
                item {
                    Text(stringResource(MR.strings.ai_format))
                    Row {
                        TextButton(enabled = job == null, onClick = { format = ExportFormat.AUTO }) {
                            Text(exportFormatLabel(format))
                        }
                        if (format != ExportFormat.AUTO && resolved != null) Text(resolved.extension.uppercase())
                    }
                    Column {
                        ExportFormat.entries.filter {
                            it != ExportFormat.AUTO && profile.accepts(it)
                        }.chunked(3).forEach { row ->
                            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                row.forEach { option ->
                                    FilterChip(
                                        enabled = job == null,
                                        selected = option == format,
                                        onClick = { format = option },
                                        label = { Text(exportFormatLabel(option)) },
                                    )
                                }
                            }
                        }
                    }
                }
                item {
                    FilterChip(
                        selected = advanced,
                        onClick = { advanced = !advanced },
                        label = { Text(stringResource(MR.strings.reader_export_advanced)) },
                    )
                    if (!advanced) return@item
                    if (canUseColor) {
                        ExportToggle(stringResource(MR.strings.reader_export_keep_color), keepColor, job == null) {
                            keepColor = it
                        }
                    }
                    ExportToggle(stringResource(MR.strings.reader_export_crop), crop, job == null) { crop = it }
                    ExportToggle(stringResource(MR.strings.reader_export_split), split, job == null) { split = it }
                    ExportToggle("Webtoon", webtoon, job == null) { webtoon = it }
                    ExportToggle(stringResource(MR.strings.reader_export_rtl), rtl, job == null) { rtl = it }
                    ExportToggle(stringResource(MR.strings.reader_export_landscape), landscape, job == null) {
                        landscape = it
                    }
                    if (resolved == ExportFormat.XTC || resolved == ExportFormat.XTCH) {
                        ExportToggle(stringResource(MR.strings.reader_export_dither), dither, job == null) {
                            dither = it
                        }
                    }
                    TextButton(enabled = job == null, onClick = {
                        panelMode = when (panelMode) {
                            "OFF" -> "ROW_BY_ROW"
                            "ROW_BY_ROW" -> "PANEL_BY_PANEL"
                            else -> "OFF"
                        }
                    }) {
                        Text(
                            stringResource(
                                when (panelMode) {
                                    "ROW_BY_ROW" -> MR.strings.reader_export_rows
                                    "PANEL_BY_PANEL" -> MR.strings.reader_export_panels
                                    else -> MR.strings.reader_export_full_page
                                },
                            ),
                        )
                    }
                    if (panelMode != "OFF") {
                        ExportToggle(
                            stringResource(MR.strings.reader_export_insert_full),
                            includeFullPage,
                            job == null,
                        ) {
                            includeFullPage = it
                        }
                    }
                }
                item {
                    if (failure) Text(uiError)
                    if (job != null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                        if (progress.second > 0) {
                            Text(stringResource(MR.strings.reader_export_progress, progress.first, progress.second))
                        }
                        TextButton(onClick = { job?.cancel() }) { Text(stringResource(MR.strings.action_cancel)) }
                    } else {
                        val input = book
                        TextButton(
                            enabled = input?.chapters?.isNotEmpty() == true && resolved != null,
                            onClick = {
                                val selectedBook = checkNotNull(input)
                                val selectedFormat = checkNotNull(resolved)
                                failure = false
                                preview = null
                                progress = 0 to 0
                                job = scope.launch {
                                    try {
                                        preview = previewEreaderExport(
                                            context,
                                            selectedBook,
                                            profile.id,
                                            selectedFormat,
                                            options,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        failure = true
                                    } finally {
                                        job = null
                                    }
                                }
                            },
                        ) { Text(stringResource(MR.strings.reader_export_preview)) }
                        Button(
                            enabled = input?.chapters?.isNotEmpty() == true &&
                                (input.missing.isEmpty() || allowPartial) && resolved != null,
                            onClick = {
                                val selectedBook = checkNotNull(input)
                                failure = false
                                result = null
                                progress = 0 to 0
                                job = scope.launch {
                                    try {
                                        val file = createEreaderExport(
                                            context,
                                            selectedBook,
                                            profile.id,
                                            format,
                                            options,
                                        ) { current, total -> progress = current to total }
                                        result = file to checkNotNull(resolved)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (_: Exception) {
                                        failure = true
                                    } finally {
                                        job = null
                                    }
                                }
                            },
                        ) { Text(stringResource(MR.strings.reader_export_create)) }
                    }
                    result?.let { (file, exportedFormat) ->
                        Text(file.name)
                        Row {
                            Button(onClick = { saveLauncher.launch(file.name) }) {
                                Text(stringResource(MR.strings.action_save))
                            }
                            TextButton(onClick = {
                                context.startActivity(
                                    file.getUriCompat(context).toShareIntent(context, exportedFormat.mime),
                                )
                            }) { Text(stringResource(MR.strings.action_share)) }
                        }
                    }
                }
            }
        }

        if (aiSetup.isNotEmpty()) {
            AiDownloadDialog(
                count = aiSetup.size,
                onDismiss = { aiSetup = emptyList() },
                onSubmit = { settings ->
                    val selected = aiSetup
                    val manga = book?.manga
                    aiSetup = emptyList()
                    if (manga != null) {
                        requestNotifications()
                        scope.launch(Dispatchers.IO) {
                            val ids = selected.mapTo(hashSetOf()) { it.id }
                            graph.aiDownloadQueue.tasks.value.filter {
                                it.chapterId in ids && it.state == AiTaskState.FAILED
                            }.forEach { graph.aiDownloadQueue.remove(it.id) }
                            graph.aiDownloadQueue.enqueue(manga, selected, settings)
                        }
                    }
                },
            )
        }
        if (showMissing) {
            AlertDialog(
                onDismissRequest = { showMissing = false },
                title = { Text(stringResource(MR.strings.reader_export_show_missing)) },
                text = {
                    LazyColumn(Modifier.heightIn(max = 320.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        items(book?.missing.orEmpty(), key = { it.id }) { Text(it.name) }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showMissing = false }) { Text(stringResource(MR.strings.action_ok)) }
                },
            )
        }
        preview?.let { image ->
            AlertDialog(
                onDismissRequest = { preview = null },
                title = { Text(stringResource(MR.strings.reader_export_preview)) },
                text = {
                    Image(
                        bitmap = image.asImageBitmap(),
                        contentDescription = stringResource(MR.strings.reader_export_preview),
                        modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                    )
                },
                confirmButton = {
                    TextButton(onClick = { preview = null }) { Text(stringResource(MR.strings.action_ok)) }
                },
            )
        }
        if (picker) {
            var filter by remember { mutableStateOf("") }
            AlertDialog(
                onDismissRequest = { picker = false },
                title = { Text(stringResource(MR.strings.reader_export_device)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = filter,
                            onValueChange = { filter = it },
                            label = { Text(stringResource(MR.strings.action_search)) },
                            singleLine = true,
                        )
                        LazyColumn(Modifier.heightIn(max = 320.dp)) {
                            items(
                                NooirDeviceProfiles.builtins.filter {
                                    it.name.contains(filter, ignoreCase = true)
                                },
                            ) { device ->
                                TextButton(onClick = {
                                    choose(device.id)
                                    picker = false
                                }) {
                                    Text(device.name)
                                }
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        picker = false
                        custom = true
                    }) {
                        Text(stringResource(MR.strings.reader_export_custom))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { picker = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
        if (custom) {
            var width by remember { mutableStateOf(profile?.width?.toString().orEmpty()) }
            var height by remember { mutableStateOf(profile?.height?.toString().orEmpty()) }
            val id = runCatching {
                NooirDeviceProfiles.custom(checkNotNull(width.toIntOrNull()), checkNotNull(height.toIntOrNull()))
            }.getOrNull()
            AlertDialog(
                onDismissRequest = { custom = false },
                title = { Text(stringResource(MR.strings.reader_export_custom)) },
                text = {
                    Column {
                        OutlinedTextField(
                            value = width,
                            onValueChange = { width = it },
                            label = { Text(stringResource(MR.strings.reader_ai_target_width_unit)) },
                        )
                        OutlinedTextField(
                            value = height,
                            onValueChange = { height = it },
                            label = { Text(stringResource(MR.strings.reader_export_height)) },
                        )
                    }
                },
                confirmButton = {
                    TextButton(enabled = id != null, onClick = {
                        id?.let(::choose)
                        custom = false
                    }) {
                        Text(stringResource(MR.strings.action_ok))
                    }
                },
                dismissButton = {
                    TextButton(onClick = { custom = false }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
        }
    }
}

@Composable
private fun ExportToggle(text: String, checked: Boolean, enabled: Boolean, onCheckedChange: (Boolean) -> Unit) {
    Row(verticalAlignment = androidx.compose.ui.Alignment.CenterVertically) {
        Checkbox(checked = checked, enabled = enabled, onCheckedChange = onCheckedChange)
        Text(text)
    }
}

@Composable
private fun exportFormatLabel(format: ExportFormat): String = when (format) {
    ExportFormat.AUTO -> stringResource(MR.strings.reader_export_format_auto)
    ExportFormat.EPUB -> stringResource(MR.strings.reader_export_format_epub3)
    ExportFormat.EPUB2 -> stringResource(MR.strings.reader_export_format_epub2)
    else -> format.name
}
