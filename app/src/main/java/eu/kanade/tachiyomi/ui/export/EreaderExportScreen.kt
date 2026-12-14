package eu.kanade.tachiyomi.ui.export

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import cafe.adriel.voyager.navigator.LocalNavigator
import cafe.adriel.voyager.navigator.currentOrThrow
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.NooirDeviceProfiles
import dev.nooir.bridge.SharpeningLevel
import dev.nooir.mangabridge.MangaConversionOptions
import eu.kanade.presentation.components.AppBar
import eu.kanade.presentation.manga.components.MangaCover
import eu.kanade.presentation.util.Screen
import eu.kanade.tachiyomi.data.download.ai.AiTaskState
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.ui.download.AiDownloadDialog
import eu.kanade.tachiyomi.ui.download.rememberDownloadNotificationPermission
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.i18n.MR
import tachiyomi.presentation.core.components.material.Scaffold
import tachiyomi.presentation.core.i18n.stringResource

internal class EreaderExportScreen(
    private val mangaId: Long? = null,
    private val chapterIds: List<Long> = emptyList(),
    private val initialSource: ChapterExportSource = ChapterExportSource.ORIGINAL,
    private val nativeOnly: Boolean = false,
    private val openPendingSession: Int? = null,
) : Screen() {
    internal val location get() = ExportScreenLocation(mangaId, chapterIds, initialSource, nativeOnly)

    @Composable
    override fun Content() {
        val context = LocalContext.current
        val navigator = LocalNavigator.currentOrThrow
        val scope = rememberCoroutineScope()
        val graph = context.appGraph
        val requestNotifications = rememberDownloadNotificationPermission()
        val backgroundExport = graph.backgroundEreaderExport
        val location = remember { this@EreaderExportScreen.location }
        val backgroundState by backgroundExport.state.collectAsStateWithLifecycle()
        val ownBackground = backgroundState.takeIf { it.location == location }
        val backgroundBusy = backgroundState.progress != null
        val lifecycleState by LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
        val queuedDownloads by graph.downloadManager.queueState.collectAsState()
        val aiTasks by graph.aiDownloadQueue.tasks.collectAsState()
        val aiProgress by graph.aiDownloadQueue.progress.collectAsState()
        val prefs = remember { context.getSharedPreferences("ereader_export", 0) }
        var edition by rememberSaveable { mutableStateOf(initialSource) }
        var imported by rememberSaveable { mutableStateOf(arrayListOf<Uri>()) }
        var book by remember { mutableStateOf<ExportBook?>(null) }
        var profileId by rememberSaveable { mutableStateOf(prefs.getString("profile", null)) }
        var format by rememberSaveable { mutableStateOf(ExportFormat.AUTO) }
        var preservedFormat by rememberSaveable { mutableStateOf(ExportFormat.EPUB) }
        var epubImageMode by rememberSaveable { mutableStateOf(EpubImageMode.PRESERVE) }
        var epubImageFormat by rememberSaveable { mutableStateOf<ArchiveImageType?>(null) }
        var keepColor by rememberSaveable { mutableStateOf(true) }
        var crop by rememberSaveable { mutableStateOf(false) }
        var split by rememberSaveable { mutableStateOf(false) }
        var webtoon by rememberSaveable { mutableStateOf(false) }
        var rtl by rememberSaveable { mutableStateOf(false) }
        var landscape by rememberSaveable { mutableStateOf(false) }
        var panelMode by rememberSaveable { mutableStateOf("OFF") }
        var includeFullPage by rememberSaveable { mutableStateOf(false) }
        var dither by rememberSaveable { mutableStateOf(false) }
        var sharpeningLevel by rememberSaveable { mutableStateOf(SharpeningLevel.OFF) }
        var allowPartial by rememberSaveable(edition, imported) { mutableStateOf(false) }
        var advanced by remember { mutableStateOf(false) }
        var showMissing by remember { mutableStateOf(false) }
        var aiSetup by remember { mutableStateOf<List<Chapter>>(emptyList()) }
        var refreshAvailability by remember { mutableIntStateOf(0) }
        var downloadChanges by remember { mutableIntStateOf(0) }
        var editingQueue by remember { mutableStateOf(false) }
        var picker by remember { mutableStateOf(false) }
        var custom by remember { mutableStateOf(false) }
        var loading by remember { mutableStateOf(false) }
        var job by remember { mutableStateOf<Job?>(null) }
        var pendingSaveSession by rememberSaveable { mutableStateOf<Int?>(null) }
        var pendingSaveTarget by rememberSaveable { mutableStateOf<Uri?>(null) }
        var showPendingExports by rememberSaveable { mutableStateOf(openPendingSession != null) }
        var discardSession by rememberSaveable { mutableStateOf<Int?>(null) }
        var pendingFolder by rememberSaveable { mutableStateOf<Uri?>(null) }
        var byChapter by rememberSaveable { mutableStateOf(false) }
        var onPc by rememberSaveable { mutableStateOf(false) }
        var failure by remember { mutableStateOf(false) }
        var preview by remember { mutableStateOf<EreaderExportPreview?>(null) }
        DisposableEffect(preview) {
            val shown = preview
            onDispose { shown?.image?.recycle() }
        }

        val profile = remember(profileId) {
            profileId?.let { id -> runCatching { NooirDeviceProfiles.forId(id) }.getOrNull() }
        }
        val preserveEpub = epubImageMode == EpubImageMode.PRESERVE
        val targetProfileId = if (preserveEpub) null else profile?.id
        val resolved = if (preserveEpub) {
            preservedFormat
        } else {
            profile?.let { runCatching { format.resolved(it.id) }.getOrNull() }
        }
        val archiveFormats = setOf(ExportFormat.CBZ, ExportFormat.EPUB, ExportFormat.EPUB2)
        val canUseColor = profile?.grayscaleOnly == false && resolved in archiveFormats
        val canSharpen = !preserveEpub && resolved?.isEpub() == true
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
            sharpeningLevel = if (canSharpen) sharpeningLevel else SharpeningLevel.OFF,
        )
        val uiError = stringResource(MR.strings.reader_export_failed)
        val fileLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { files ->
            if (files.isNotEmpty()) {
                book = null
                imported = ArrayList(files)
            }
        }
        val saveLauncher =
            rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
                pendingSaveTarget = result.data?.data?.takeIf { result.resultCode == Activity.RESULT_OK }
                if (pendingSaveTarget == null) pendingSaveSession = null
            }
        fun chooseSaveLocation(export: PendingEreaderExport) {
            if (pendingSaveSession != null || backgroundExport.state.value.progress != null) return
            pendingSaveSession = export.session
            backgroundExport.clearSaveRequest(export.session)
            val intent = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .setType(export.format.mime)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .putExtra(Intent.EXTRA_TITLE, export.filename)
            try {
                saveLauncher.launch(intent)
            } catch (_: Exception) {
                pendingSaveSession = null
                context.toast(MR.strings.reader_export_save_failed)
            }
        }
        LaunchedEffect(pendingSaveTarget, lifecycleState, backgroundBusy) {
            val destination = pendingSaveTarget ?: return@LaunchedEffect
            if (lifecycleState != Lifecycle.State.RESUMED || backgroundBusy) return@LaunchedEffect
            val session = pendingSaveSession
            pendingSaveTarget = null
            pendingSaveSession = null
            if (session != null && backgroundExport.saveFile(location, session, destination)) {
                requestNotifications()
            } else {
                context.toast(MR.strings.reader_export_save_failed)
            }
        }
        LaunchedEffect(openPendingSession) {
            openPendingSession?.let(backgroundExport::clearSaveRequest)
        }
        LaunchedEffect(backgroundState.saveRequest, lifecycleState, navigator.lastItem, backgroundBusy) {
            val session = backgroundState.saveRequest ?: return@LaunchedEffect
            if (lifecycleState == Lifecycle.State.RESUMED && navigator.lastItem == this@EreaderExportScreen &&
                pendingSaveSession == null && !backgroundBusy && !showPendingExports
            ) {
                backgroundState.pending.firstOrNull { it.session == session && it.location == location }
                    ?.let(::chooseSaveLocation)
            }
        }
        val folderLauncher = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
            pendingFolder = uri
        }
        val terminalAi = aiTasks.filter { it.mangaId == mangaId && it.state == AiTaskState.COMPLETE }.map { it.id }
        val normalQueueIds = queuedDownloads.filter { it.manga.id == mangaId }.map { it.chapter.id }
        LaunchedEffect(mangaId, edition) {
            if (mangaId != null && edition == ChapterExportSource.ORIGINAL) {
                launch {
                    graph.downloadManager.progressFlow().collect { item ->
                        if (item.manga.id == mangaId) downloadChanges++
                    }
                }
                graph.downloadManager.statusFlow().collect { item ->
                    if (item.manga.id == mangaId) {
                        downloadChanges++
                        if (item.status == Download.State.DOWNLOADED || item.status == Download.State.ERROR) {
                            refreshAvailability++
                        }
                    }
                }
            }
        }
        val availabilityRevision = remember(
            mangaId,
            edition,
            imported,
            refreshAvailability,
            terminalAi,
            normalQueueIds,
        ) { Any() }
        var checkedAvailability by remember { mutableStateOf<Any?>(null) }
        LaunchedEffect(availabilityRevision) {
            failure = false
            loading = book == null && (mangaId != null || imported.isNotEmpty())
            try {
                val updated = when {
                    mangaId != null -> loadExportBook(context, mangaId, chapterIds, edition)
                    imported.isNotEmpty() -> loadImportedExport(context, imported)
                    else -> null
                }
                if (updated != book) book = updated
                checkedAvailability = availabilityRevision
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                failure = true
            } finally {
                loading = false
            }
        }
        LaunchedEffect(pendingFolder, checkedAvailability, failure, lifecycleState) {
            val destination = pendingFolder ?: return@LaunchedEffect
            if (lifecycleState != Lifecycle.State.RESUMED) return@LaunchedEffect
            if (checkedAvailability != availabilityRevision && !failure) return@LaunchedEffect
            pendingFolder = null
            val selected = book
            val canExport = !failure && selected?.chapters?.isNotEmpty() == true &&
                (selected.missing.isEmpty() || allowPartial)
            val started = if (!canExport || selected == null) {
                false
            } else if (nativeOnly) {
                backgroundExport.saveChapters(location, selected, edition, destination)
            } else if (resolved != null && byChapter) {
                backgroundExport.exportChapters(
                    location,
                    selected,
                    targetProfileId,
                    resolved,
                    options,
                    epubImageMode,
                    epubImageFormat,
                    destination,
                    onPc,
                )
            } else {
                false
            }
            if (started) {
                requestNotifications()
            } else {
                context.toast(uiError)
            }
        }
        LaunchedEffect(
            profileId,
            format,
            preservedFormat,
            epubImageMode,
            epubImageFormat,
            options.sharpeningLevel,
            keepColor,
            crop,
            split,
            webtoon,
            rtl,
            landscape,
            panelMode,
            includeFullPage,
            dither,
        ) {
            preview = null
        }

        fun choose(device: String) {
            profileId = device
            prefs.edit().putString("profile", device).apply()
            if (!NooirDeviceProfiles.forId(device).accepts(format)) format = ExportFormat.AUTO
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
            bottomBar = {
                if (backgroundState.pending.isNotEmpty()) {
                    Surface(tonalElevation = 2.dp) {
                        TextButton(
                            onClick = { showPendingExports = true },
                            modifier = Modifier.fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp),
                        ) { Text(stringResource(MR.strings.reader_export_pending_title)) }
                    }
                }
            },
        ) { padding ->
            LazyColumn(
                modifier = Modifier.padding(horizontal = 16.dp),
                contentPadding = padding,
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                ownBackground?.let { work ->
                    item { BackgroundExportPanel(work, onCancel = { backgroundExport.cancel(work.session) }) }
                }
                if (backgroundBusy && ownBackground == null) {
                    backgroundState.location?.let { runningLocation ->
                        item {
                            TextButton(onClick = { navigator.push(runningLocation.screen()) }) {
                                Text(stringResource(MR.strings.reader_export_background_open))
                            }
                        }
                    }
                }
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
                            val missingIds =
                                remember(selected.missing) { selected.missing.mapTo(hashSetOf()) { it.id } }
                            val originals = remember(edition, missingIds, queuedDownloads, downloadChanges) {
                                if (edition == ChapterExportSource.ORIGINAL) {
                                    queuedDownloads.filter { it.chapter.id in missingIds }
                                } else {
                                    emptyList()
                                }
                            }
                            val enhanced = if (edition == ChapterExportSource.AI) {
                                aiTasks.filter { it.chapterId in missingIds }
                            } else {
                                emptyList()
                            }
                            val pendingOriginals = originals.filter {
                                it.status == Download.State.QUEUE || it.status == Download.State.DOWNLOADING
                            }
                            val pendingEnhanced = enhanced.filter {
                                it.state == AiTaskState.QUEUED || it.state == AiTaskState.WAITING ||
                                    it.state == AiTaskState.PAUSED
                            }
                            val pendingIds = pendingOriginals.mapTo(hashSetOf()) { it.chapter.id }.apply {
                                pendingEnhanced.mapTo(this) { it.chapterId }
                            }
                            val failedCount = originals.count { it.status == Download.State.ERROR } +
                                enhanced.count { it.state == AiTaskState.FAILED }
                            val activeOriginals = pendingOriginals.filter { it.status == Download.State.DOWNLOADING }
                            val activeEnhanced = pendingEnhanced.firstOrNull { it.id == aiProgress?.id }
                            val enhancedProgress = aiProgress?.takeIf { activeEnhanced != null && it.total > 0 }
                            val currentOriginal = activeOriginals.firstOrNull()
                            val currentChapter = currentOriginal?.chapter?.name ?: activeEnhanced?.chapter
                            val currentPercent = currentOriginal?.progress ?: enhancedProgress?.let {
                                (100L * it.done / it.total).toInt().coerceIn(0, 100)
                            }
                            val partial = activeOriginals.sumOf { it.progress.coerceIn(0, 100) / 100.0 }
                            val overallProgress = ((ready + partial) / (ready + selected.missing.size)).toFloat()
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
                                    if (editingQueue && pendingIds.isEmpty()) {
                                        Text(stringResource(MR.strings.reader_export_updating_queue))
                                        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 8.dp))
                                    }
                                    if (pendingIds.isNotEmpty()) {
                                        Text(
                                            stringResource(
                                                MR.strings.reader_export_downloads_pending_count,
                                                pendingIds.size,
                                            ),
                                            modifier = Modifier.padding(top = 4.dp),
                                        )
                                        LinearProgressIndicator(
                                            progress = { overallProgress },
                                            modifier = Modifier.fillMaxWidth().padding(vertical = 8.dp),
                                        )
                                        if (currentChapter != null) {
                                            Text(
                                                if (currentPercent == null) {
                                                    currentChapter
                                                } else {
                                                    stringResource(
                                                        MR.strings.reader_export_download_current,
                                                        currentChapter,
                                                        currentPercent,
                                                    )
                                                },
                                                style = MaterialTheme.typography.bodyMedium,
                                            )
                                        } else if (pendingEnhanced.any { it.state == AiTaskState.WAITING }) {
                                            Text(stringResource(MR.strings.ai_waiting_connection))
                                        } else if (pendingEnhanced.any { it.state == AiTaskState.PAUSED }) {
                                            Text(stringResource(MR.strings.ai_paused))
                                        }
                                        TextButton(
                                            enabled = !editingQueue,
                                            onClick = {
                                                editingQueue = true
                                                scope.launch {
                                                    try {
                                                        if (pendingOriginals.isNotEmpty()) {
                                                            graph.downloadManager.cancelQueuedDownloads(
                                                                pendingOriginals,
                                                            )
                                                        } else {
                                                            withContext(Dispatchers.IO) {
                                                                graph.aiDownloadQueue.cancelPending(
                                                                    pendingEnhanced.mapTo(hashSetOf()) { it.id },
                                                                )
                                                            }
                                                        }
                                                    } catch (error: CancellationException) {
                                                        throw error
                                                    } catch (_: Exception) {
                                                        context.toast(uiError)
                                                    } finally {
                                                        editingQueue = false
                                                    }
                                                }
                                            },
                                        ) {
                                            Text(stringResource(MR.strings.reader_export_cancel_downloads))
                                        }
                                    }
                                    if (failedCount > 0) {
                                        Text(
                                            stringResource(
                                                MR.strings.reader_export_downloads_failed_count,
                                                failedCount,
                                            ),
                                        )
                                    }
                                    TextButton(onClick = { showMissing = true }) {
                                        Text(stringResource(MR.strings.reader_export_show_missing))
                                    }
                                    if (pendingIds.isEmpty() &&
                                        !editingQueue &&
                                        checkedAvailability === availabilityRevision &&
                                        selected.manga != null
                                    ) {
                                        Button(
                                            enabled = job == null,
                                            onClick = {
                                                if (edition == ChapterExportSource.AI) {
                                                    aiSetup = selected.missing
                                                } else {
                                                    requestNotifications()
                                                    editingQueue = true
                                                    scope.launch {
                                                        try {
                                                            graph.downloadManager.downloadChapters(
                                                                selected.manga,
                                                                selected.missing,
                                                            )
                                                            graph.downloadManager.startDownloads()
                                                        } catch (error: CancellationException) {
                                                            throw error
                                                        } catch (_: Exception) {
                                                            context.toast(uiError)
                                                        } finally {
                                                            editingQueue = false
                                                        }
                                                    }
                                                }
                                            },
                                        ) {
                                            val action = if (edition == ChapterExportSource.ORIGINAL) {
                                                MR.strings.reader_export_download_missing
                                            } else {
                                                MR.strings.reader_export_prepare_missing
                                            }
                                            Text(stringResource(action, selected.missing.size))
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
                        Button(
                            onClick = { folderLauncher.launch(null) },
                            enabled = !backgroundBusy &&
                                selected?.chapters?.isNotEmpty() == true &&
                                (selected.missing.isEmpty() || allowPartial),
                        ) { Text(stringResource(MR.strings.reader_export_save_series)) }
                        if (failure) Text(uiError)
                    }
                    return@LazyColumn
                }
                item {
                    ExportModeOptions(epubImageMode, job == null) { mode ->
                        epubImageMode = mode
                        if (mode == EpubImageMode.OPTIMIZE && profile == null) picker = true
                    }
                }
                item {
                    Text(stringResource(MR.strings.reader_export_file_layout))
                    FlowRow(
                        modifier = Modifier.selectableGroup(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        FilterChip(
                            selected = !byChapter,
                            onClick = { byChapter = false },
                            enabled = !backgroundBusy && job == null,
                            label = { Text(stringResource(MR.strings.reader_export_single_file)) },
                        )
                        FilterChip(
                            selected = byChapter,
                            onClick = { byChapter = true },
                            enabled = !backgroundBusy && job == null,
                            label = { Text(stringResource(MR.strings.reader_export_file_per_chapter)) },
                        )
                    }
                    if (byChapter) Text(stringResource(MR.strings.reader_export_file_per_chapter_hint))
                }
                if (preserveEpub) {
                    item {
                        Text(stringResource(MR.strings.ai_format))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(ExportFormat.EPUB, ExportFormat.EPUB2).forEach { choice ->
                                FilterChip(
                                    enabled = job == null,
                                    selected = choice == preservedFormat,
                                    onClick = { preservedFormat = choice },
                                    label = { Text(exportFormatLabel(choice)) },
                                )
                            }
                        }
                    }
                } else {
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
                }
                item {
                    ExportToggle(
                        stringResource(MR.strings.reader_export_companion),
                        onPc,
                        !backgroundBusy && job == null,
                    ) { onPc = it }
                    if (onPc) {
                        Text(
                            stringResource(MR.strings.reader_export_companion_summary),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
                if (resolved?.isEpub() == true) {
                    item {
                        EpubImageFormatOptions(epubImageFormat, !backgroundBusy && job == null) { epubImageFormat = it }
                    }
                }
                item {
                    if (preserveEpub) {
                        ExportToggle(stringResource(MR.strings.reader_export_crop), crop, job == null) { crop = it }
                        ExportToggle(stringResource(MR.strings.reader_export_landscape), landscape, job == null) {
                            landscape = it
                        }
                        if (landscape) {
                            Text(
                                stringResource(MR.strings.reader_export_epub_landscape_summary),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        ExportToggle(stringResource(MR.strings.reader_export_rtl), rtl, job == null) { rtl = it }
                        return@item
                    }
                    if (canSharpen) {
                        SharpeningOptions(sharpeningLevel, job == null) { sharpeningLevel = it }
                    }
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
                        TextButton(onClick = { job?.cancel() }) { Text(stringResource(MR.strings.action_cancel)) }
                    } else {
                        val input = book
                        TextButton(
                            enabled = input?.chapters?.isNotEmpty() == true && resolved != null &&
                                !backgroundBusy && pendingSaveSession == null,
                            onClick = {
                                val selectedBook = checkNotNull(input)
                                val selectedFormat = checkNotNull(resolved)
                                failure = false
                                preview = null
                                job = scope.launch {
                                    try {
                                        preview = previewEreaderExport(
                                            context,
                                            selectedBook,
                                            targetProfileId,
                                            selectedFormat,
                                            options,
                                            epubImageMode,
                                            epubImageFormat,
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        context.logcat(LogPriority.WARN, e) { "E-reader export failed" }
                                        failure = true
                                    } finally {
                                        job = null
                                    }
                                }
                            },
                        ) { Text(stringResource(MR.strings.reader_export_preview)) }
                        Button(
                            enabled = input?.chapters?.isNotEmpty() == true &&
                                (input.missing.isEmpty() || allowPartial) && resolved != null &&
                                !backgroundBusy && pendingSaveSession == null,
                            onClick = {
                                val selectedBook = checkNotNull(input)
                                val exportedFormat = checkNotNull(resolved)
                                failure = false
                                if (byChapter) {
                                    folderLauncher.launch(null)
                                } else {
                                    val started = backgroundExport.prepare(
                                        location,
                                        selectedBook,
                                        targetProfileId,
                                        exportedFormat,
                                        options,
                                        epubImageMode,
                                        epubImageFormat,
                                        onPc,
                                    )
                                    if (started) requestNotifications()
                                }
                            },
                        ) {
                            Text(
                                stringResource(
                                    if (byChapter) {
                                        MR.strings.reader_export_choose_folder_and_export
                                    } else {
                                        MR.strings.reader_export_create
                                    },
                                ),
                            )
                        }
                    }
                }
            }
        }

        if (showPendingExports && backgroundState.pending.isNotEmpty() && discardSession == null) {
            PendingExportsDialog(
                exports = backgroundState.pending.sortedBy { if (it.session == openPendingSession) 0 else 1 },
                canSave = !backgroundBusy && job == null && pendingSaveSession == null,
                onSave = {
                    showPendingExports = false
                    chooseSaveLocation(it)
                },
                onShare = {
                    context.startActivity(
                        checkNotNull(it.result).file.getUriCompat(context).toShareIntent(context, it.format.mime),
                    )
                },
                onDiscard = { discardSession = it.session },
                onDismiss = { showPendingExports = false },
            )
        }
        backgroundState.pending.firstOrNull { it.session == discardSession }?.let { export ->
            AlertDialog(
                onDismissRequest = { discardSession = null },
                title = { Text(stringResource(MR.strings.reader_export_pending_discard)) },
                text = {
                    Text(stringResource(MR.strings.reader_export_pending_discard_confirm, export.filename))
                },
                confirmButton = {
                    TextButton(
                        onClick = {
                            discardSession = null
                            scope.launch {
                                if (!backgroundExport.discardPending(export.session)) {
                                    context.toast(MR.strings.reader_export_pending_discard_failed)
                                }
                            }
                        },
                    ) { Text(stringResource(MR.strings.reader_export_pending_discard)) }
                },
                dismissButton = {
                    TextButton(onClick = { discardSession = null }) { Text(stringResource(MR.strings.action_cancel)) }
                },
            )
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
                        editingQueue = true
                        scope.launch {
                            try {
                                withContext(Dispatchers.IO) {
                                    val ids = selected.mapTo(hashSetOf()) { it.id }
                                    graph.aiDownloadQueue.tasks.value.filter {
                                        it.chapterId in ids && it.state == AiTaskState.FAILED
                                    }.forEach { graph.aiDownloadQueue.remove(it.id) }
                                    graph.aiDownloadQueue.enqueue(manga, selected, settings)
                                }
                            } catch (error: CancellationException) {
                                throw error
                            } catch (_: Exception) {
                                context.toast(uiError)
                            } finally {
                                editingQueue = false
                            }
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
        preview?.let { result ->
            AlertDialog(
                onDismissRequest = { preview = null },
                title = { Text(stringResource(MR.strings.reader_export_preview)) },
                text = {
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (result.skippedMarginCrop) Text(stringResource(MR.strings.reader_export_crop_skipped))
                        Image(
                            bitmap = result.image.asImageBitmap(),
                            contentDescription = stringResource(MR.strings.reader_export_preview),
                            modifier = Modifier.fillMaxWidth().heightIn(max = 480.dp),
                        )
                    }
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
private fun ExportModeOptions(mode: EpubImageMode, enabled: Boolean, onChange: (EpubImageMode) -> Unit) {
    Column {
        Text(stringResource(MR.strings.reader_export_mode), style = MaterialTheme.typography.titleMedium)
        listOf(EpubImageMode.PRESERVE, EpubImageMode.OPTIMIZE).forEach { choice ->
            FilterChip(
                enabled = enabled,
                selected = mode == choice,
                onClick = { onChange(choice) },
                label = {
                    Text(
                        stringResource(
                            if (choice == EpubImageMode.OPTIMIZE) {
                                MR.strings.reader_export_epub_optimize
                            } else {
                                MR.strings.reader_export_epub_preserve
                            },
                        ),
                    )
                },
            )
        }
        Text(
            stringResource(
                if (mode == EpubImageMode.OPTIMIZE) {
                    MR.strings.reader_export_epub_optimize_summary
                } else {
                    MR.strings.reader_export_epub_preserve_summary
                },
            ),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

@Composable
private fun EpubImageFormatOptions(
    selected: ArchiveImageType?,
    enabled: Boolean,
    onChange: (ArchiveImageType?) -> Unit,
) {
    Text(stringResource(MR.strings.reader_export_epub_image_format), style = MaterialTheme.typography.titleMedium)
    FlowRow(
        modifier = Modifier.selectableGroup(),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        listOf(null, ArchiveImageType.JPEG, ArchiveImageType.PNG).forEach { format ->
            FilterChip(
                selected = selected == format,
                onClick = { onChange(format) },
                enabled = enabled,
                label = {
                    Text(
                        when (format) {
                            null -> stringResource(MR.strings.reader_export_epub_image_auto)
                            ArchiveImageType.JPEG -> "JPG"
                            ArchiveImageType.PNG -> "PNG"
                        },
                    )
                },
            )
        }
    }
    val summary = when (selected) {
        null -> MR.strings.reader_export_epub_image_auto_summary
        ArchiveImageType.JPEG -> MR.strings.reader_export_epub_image_jpg_summary
        ArchiveImageType.PNG -> MR.strings.reader_export_epub_image_png_summary
    }
    Text(
        stringResource(summary),
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
}

@Composable
private fun SharpeningOptions(level: SharpeningLevel, enabled: Boolean, onChange: (SharpeningLevel) -> Unit) {
    Column {
        Text(stringResource(MR.strings.reader_export_sharpening), style = MaterialTheme.typography.titleMedium)
        FlowRow(
            modifier = Modifier.selectableGroup(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            SharpeningLevel.entries.forEach { choice ->
                FilterChip(
                    enabled = enabled,
                    selected = choice == level,
                    onClick = { onChange(choice) },
                    label = {
                        Text(
                            stringResource(
                                when (choice) {
                                    SharpeningLevel.OFF -> MR.strings.reader_export_sharpening_off
                                    SharpeningLevel.LIGHT -> MR.strings.reader_export_sharpening_light
                                    SharpeningLevel.MEDIUM -> MR.strings.reader_export_sharpening_medium
                                    SharpeningLevel.STRONG -> MR.strings.reader_export_sharpening_strong
                                },
                            ),
                        )
                    },
                )
            }
        }
        if (level != SharpeningLevel.OFF) {
            Text(
                stringResource(MR.strings.reader_export_sharpening_time),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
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
