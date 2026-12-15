package eu.kanade.tachiyomi.ui.export

import android.content.Context
import android.net.Uri
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ExportFormat
import dev.nooir.mangabridge.MangaConversionOptions
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import java.io.File

@Serializable
internal data class ExportScreenLocation(
    val mangaId: Long?,
    val chapterIds: List<Long>,
    val initialSource: ChapterExportSource,
    val nativeOnly: Boolean,
)

internal enum class BackgroundExportPhase {
    UPLOADING,
    PREPARING,
    SAVING_CHAPTERS,
    EXPORTING_CHAPTERS,
    COPYING,
    VERIFYING,
}

internal data class BackgroundExportProgress(
    val phase: BackgroundExportPhase,
    val completed: Int = 0,
    val total: Int = 0,
)

internal enum class BackgroundExportOutcome {
    READY,
    SAVED,
    CANCELLED,
    PREPARE_FAILED,
    COMPANION_UNAVAILABLE,
    COMPANION_STORAGE_FULL,
    COMPANION_CONNECTION_LOST,
    ANDROID_STORAGE_FULL,
    FOLDER_FAILED,
    SAVE_FAILED,
    OCCUPIED,
    PARTIAL,
    ;

    val message get() = when (this) {
        READY -> MR.strings.reader_export_background_ready
        SAVED -> MR.strings.reader_export_saved
        CANCELLED -> MR.strings.reader_export_save_cancelled
        PREPARE_FAILED -> MR.strings.reader_export_failed
        COMPANION_UNAVAILABLE -> MR.strings.reader_export_companion_unavailable
        COMPANION_STORAGE_FULL -> MR.strings.reader_export_companion_storage_full
        COMPANION_CONNECTION_LOST -> MR.strings.reader_export_companion_connection_lost
        ANDROID_STORAGE_FULL -> MR.strings.reader_export_android_storage_full
        FOLDER_FAILED -> MR.strings.reader_export_save_folder_failed
        SAVE_FAILED -> MR.strings.reader_export_save_failed
        OCCUPIED -> MR.strings.reader_export_save_occupied
        PARTIAL -> MR.strings.reader_export_save_partial
    }
}

internal data class ExportQueueEntry(
    val session: Int,
    val location: ExportScreenLocation,
    val title: String,
    val chapters: Int,
    val format: ExportFormat?,
    val onPc: Boolean,
    val sourceSession: Int? = null,
    val manga: Manga? = null,
)

internal data class FinishedExport(
    val entry: ExportQueueEntry,
    val outcome: BackgroundExportOutcome,
)

internal data class BackgroundExportState(
    val session: Int = 0,
    val location: ExportScreenLocation? = null,
    val filename: String? = null,
    val progress: BackgroundExportProgress? = null,
    val pending: List<PendingEreaderExport> = emptyList(),
    val saveRequest: Int? = null,
    val stopping: Boolean = false,
    val foregroundUnavailable: Boolean = false,
    val outcome: BackgroundExportOutcome? = null,
    val verifiedChapters: BackgroundExportProgress? = null,
    val skippedChapterMarginCrop: Boolean = false,
    val active: ExportQueueEntry? = null,
    val waiting: List<ExportQueueEntry> = emptyList(),
    val finished: List<FinishedExport> = emptyList(),
)

@Inject
@SingleIn(AppScope::class)
class BackgroundEreaderExport(
    context: Context,
    @AppCoroutineScope private val scope: CoroutineScope,
    private val companion: CompanionBookClient,
) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("ereader_background", Context.MODE_PRIVATE)
    private val pendingStore = PendingEreaderExports(File(app.filesDir, "pending-reader-exports"))
    private val mutableState = MutableStateFlow(BackgroundExportState(pending = restorePending()))
    internal val state = mutableState.asStateFlow()
    private var task: Job? = null
    private val waiting = ArrayDeque<ExportWork>()

    private data class ExportWork(
        val entry: ExportQueueEntry,
        val progress: BackgroundExportProgress,
        val failure: BackgroundExportOutcome,
        val operation: suspend (Int) -> Unit,
    )

    internal fun prepare(
        location: ExportScreenLocation,
        book: ExportBook,
        profileId: String?,
        format: ExportFormat,
        options: MangaConversionOptions,
        mode: EpubImageMode,
        epubImageFormat: ArchiveImageType?,
        onPc: Boolean = false,
    ) = start(
        location,
        book.metadata.title,
        BackgroundExportProgress(BackgroundExportPhase.PREPARING, total = book.chapters.size),
        BackgroundExportOutcome.PREPARE_FAILED,
        format = format,
        onPc = onPc,
        manga = book.manga,
    ) { session ->
        val pending = if (onPc) {
            val remote = companion.export(
                book,
                profileId,
                format,
                options,
                mode,
                epubImageFormat,
                onUpload = { current, total ->
                    progress(session, BackgroundExportProgress(BackgroundExportPhase.UPLOADING, current, total))
                },
                onProgress = { current, total ->
                    progress(session, BackgroundExportProgress(BackgroundExportPhase.PREPARING, current, total))
                },
            )
            val filename = "${safeExportTitle(book.metadata.title).take(120)}.${format.extension}"
            PendingEreaderExport(
                session,
                location,
                null,
                format,
                remote,
                filename,
                book.metadata.title,
                book.chapters.size,
            )
        } else {
            val result =
                createEreaderExport(app, book, profileId, format, options, mode, epubImageFormat) { current, total ->
                    progress(session, BackgroundExportProgress(BackgroundExportPhase.PREPARING, current, total))
                }
            PendingEreaderExport(
                session,
                location,
                result,
                format,
                title = book.metadata.title,
                chapters = book.chapters.size,
            )
        }
        withContext(NonCancellable) {
            val stored = withContext(Dispatchers.IO) { pendingStore.keep(pending) }
            mutableState.update {
                it.copy(
                    filename = stored.filename,
                    pending = listOf(stored) + it.pending,
                    saveRequest = session,
                    outcome = BackgroundExportOutcome.READY,
                )
            }
        }
    }

    internal fun saveChapters(
        location: ExportScreenLocation,
        book: ExportBook,
        edition: ChapterExportSource,
        destination: Uri,
    ) = start(
        location,
        book.metadata.title,
        BackgroundExportProgress(BackgroundExportPhase.SAVING_CHAPTERS, total = book.chapters.size),
        BackgroundExportOutcome.FOLDER_FAILED,
        format = ExportFormat.CBZ,
        manga = book.manga,
    ) { session ->
        saveDownloadedSeries(app, book, edition, location.chapterIds, destination) { current, total ->
            progress(session, BackgroundExportProgress(BackgroundExportPhase.SAVING_CHAPTERS, current, total))
        }
        mutableState.update { it.copy(outcome = BackgroundExportOutcome.SAVED) }
    }

    internal fun exportChapters(
        location: ExportScreenLocation,
        book: ExportBook,
        profileId: String?,
        format: ExportFormat,
        options: MangaConversionOptions,
        mode: EpubImageMode,
        epubImageFormat: ArchiveImageType?,
        destination: Uri,
        onPc: Boolean = false,
    ): Boolean {
        val initial = BackgroundExportProgress(BackgroundExportPhase.EXPORTING_CHAPTERS, total = book.chapters.size)
        return start(
            location,
            book.metadata.title,
            initial,
            BackgroundExportOutcome.FOLDER_FAILED,
            format = format,
            onPc = onPc,
            manga = book.manga,
        ) { session ->
            exportSeriesByChapter(
                app,
                book,
                profileId,
                format,
                options,
                mode,
                epubImageFormat,
                destination,
                onFolder = { name -> mutableState.update { it.copy(filename = name) } },
                companion = companion.takeIf { onPc },
                onRemoteSaveFailure = { result, filename ->
                    val export = pendingStore.keep(
                        PendingEreaderExport(session, location, null, format, result, filename, book.metadata.title, 1),
                    )
                    mutableState.update { it.copy(pending = listOf(export) + it.pending) }
                },
                onVerifiedChapter = { count, skippedCrop ->
                    val verified = initial.copy(completed = count)
                    mutableState.update {
                        it.copy(
                            progress = verified,
                            verifiedChapters = verified,
                            skippedChapterMarginCrop = it.skippedChapterMarginCrop || skippedCrop,
                        )
                    }
                },
            )
            mutableState.update { it.copy(outcome = BackgroundExportOutcome.SAVED) }
        }
    }

    internal fun saveFile(pendingSession: Int, destination: Uri): Boolean {
        val snapshot = state.value
        if (snapshot.active?.sourceSession == pendingSession ||
            snapshot.waiting.any { it.sourceSession == pendingSession }
        ) {
            return false
        }
        val prepared = snapshot.pending.firstOrNull { it.session == pendingSession } ?: return false
        return start(
            prepared.location,
            prepared.title,
            BackgroundExportProgress(BackgroundExportPhase.COPYING, total = 100),
            BackgroundExportOutcome.SAVE_FAILED,
            format = prepared.format,
            onPc = prepared.remote != null,
            sourceSession = pendingSession,
        ) { session ->
            val onProgress: (ExportSaveProgress) -> Unit = {
                val phase = if (it.stage == ExportSaveStage.VERIFYING) {
                    BackgroundExportPhase.VERIFYING
                } else {
                    BackgroundExportPhase.COPYING
                }
                progress(session, BackgroundExportProgress(phase, it.percent, 100))
            }
            val remote = prepared.remote
            if (remote != null) {
                companion.save(remote, destination, destinationIsNew = false, onProgress)
            } else {
                savePreparedExport(app, checkNotNull(prepared.result).file, destination, onProgress = onProgress)
            }
            withContext(NonCancellable) {
                removePending(prepared)
                mutableState.update { it.copy(outcome = BackgroundExportOutcome.SAVED) }
            }
        }
    }

    internal fun clearSaveRequest(session: Int) {
        mutableState.update { if (it.saveRequest == session) it.copy(saveRequest = null) else it }
    }

    internal suspend fun discardPending(session: Int): Boolean {
        val snapshot = state.value
        if (snapshot.active?.sourceSession == session ||
            snapshot.waiting.any { it.sourceSession == session }
        ) {
            return false
        }
        val export = snapshot.pending.firstOrNull { it.session == session } ?: return false
        // Hide the choice before issuing any I/O so it cannot be selected for saving concurrently.
        mutableState.update {
            it.copy(
                pending = it.pending.filterNot { pending -> pending.session == session },
                saveRequest = it.saveRequest.takeUnless { it == session },
            )
        }
        return withContext(NonCancellable) {
            if (removePending(export)) {
                true
            } else {
                mutableState.update {
                    it.copy(pending = (it.pending + export).sortedByDescending { book -> book.session })
                }
                false
            }
        }
    }

    private suspend fun removePending(export: PendingEreaderExport): Boolean {
        val removed = withContext(Dispatchers.IO) {
            runCatching {
                pendingStore.remove(export)
                export.remote?.let { companion.release(it) }
                if (preferences.getString("prepared", null)?.let(::legacySession) == export.session) {
                    preferences.edit().remove("prepared").apply()
                }
            }.onFailure { logcat(LogPriority.WARN, it) { "Could not remove pending e-reader export" } }.isSuccess
        }
        if (removed) {
            mutableState.update {
                it.copy(
                    pending = it.pending.filterNot { pending -> pending.session == export.session },
                    saveRequest = it.saveRequest.takeUnless { it == export.session },
                )
            }
        }
        return removed
    }

    internal fun serviceUnavailable(session: Int) {
        mutableState.update {
            if (it.session == session && it.progress != null) it.copy(foregroundUnavailable = true) else it
        }
    }

    internal fun cancel(session: Int) {
        if (waiting.removeAll { it.entry.session == session }) {
            mutableState.update { it.copy(waiting = waiting.map(ExportWork::entry)) }
        } else if (state.value.active?.session == session) {
            mutableState.update { it.copy(stopping = true) }
            task?.cancel()
        }
    }

    internal fun clearFinished() {
        mutableState.update { it.copy(finished = emptyList()) }
    }

    internal fun stopQueue() {
        waiting.clear()
        mutableState.update { it.copy(waiting = emptyList()) }
        state.value.active?.let { cancel(it.session) }
    }

    private fun start(
        location: ExportScreenLocation,
        filename: String,
        initialProgress: BackgroundExportProgress,
        failure: BackgroundExportOutcome,
        format: ExportFormat?,
        onPc: Boolean = false,
        sourceSession: Int? = null,
        manga: Manga? = null,
        operation: suspend (Int) -> Unit,
    ): Boolean {
        val previous = state.value
        val session = maxOf(
            previous.session,
            preferences.getInt("lastSession", 0),
            previous.pending.firstOrNull()?.session ?: 0,
        ) + 1
        preferences.edit().putInt("lastSession", session).apply()
        val chapters = if (sourceSession == null) initialProgress.total else 0
        val entry = ExportQueueEntry(session, location, filename, chapters, format, onPc, sourceSession, manga)
        val work = ExportWork(entry, initialProgress, failure, operation)
        if (previous.active == null) {
            execute(work, startService = true)
        } else {
            waiting.addLast(work)
            mutableState.update { it.copy(waiting = waiting.map(ExportWork::entry)) }
        }
        return true
    }

    private fun execute(work: ExportWork, startService: Boolean) {
        val session = work.entry.session
        mutableState.update {
            it.copy(
                session = session,
                location = work.entry.location,
                filename = work.entry.title,
                progress = work.progress,
                active = work.entry,
                waiting = waiting.map(ExportWork::entry),
                stopping = false,
                outcome = null,
                verifiedChapters = null,
                skippedChapterMarginCrop = false,
                foregroundUnavailable = !startService && it.foregroundUnavailable,
            )
        }
        val nextTask = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                if (startService) {
                    try {
                        EreaderExportService.start(app, session)
                    } catch (error: RuntimeException) {
                        logcat(LogPriority.WARN, error) { "Could not start background export service" }
                        serviceUnavailable(session)
                    }
                }
                work.operation(session)
            } catch (e: CancellationException) {
                mutableState.update { it.copy(outcome = BackgroundExportOutcome.CANCELLED) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Background e-reader export failed" }
                val outcome = when (e.asAndroidBookStorageFailure()) {
                    is CompanionBookUnavailable -> BackgroundExportOutcome.COMPANION_UNAVAILABLE
                    is CompanionBookStorageFull -> BackgroundExportOutcome.COMPANION_STORAGE_FULL
                    is CompanionBookConnectionLost -> BackgroundExportOutcome.COMPANION_CONNECTION_LOST
                    is AndroidBookStorageFull -> BackgroundExportOutcome.ANDROID_STORAGE_FULL
                    is ExportDestinationOccupied -> BackgroundExportOutcome.OCCUPIED
                    is ExportPartialFileRemains -> BackgroundExportOutcome.PARTIAL
                    else -> work.failure
                }
                mutableState.update { it.copy(outcome = outcome) }
            } finally {
                mutableState.update { state ->
                    val outcome = state.outcome ?: work.failure
                    val finished = FinishedExport(work.entry, outcome)
                    state.copy(finished = (listOf(finished) + state.finished).take(20))
                }
                val next = waiting.removeFirstOrNull()
                if (next != null) {
                    execute(next, startService = false)
                } else {
                    task = null
                    mutableState.update { it.copy(progress = null, stopping = false, active = null) }
                }
            }
        }
        task = nextTask
        nextTask.start()
    }

    private fun progress(session: Int, value: BackgroundExportProgress) {
        mutableState.update { if (it.session == session) it.copy(progress = value) else it }
    }

    private fun restorePending(): List<PendingEreaderExport> {
        val pending = pendingStore.load()
        val serialized = preferences.getString("prepared", null) ?: return pending
        val session = legacySession(serialized)
        val legacy = runCatching {
            check(session != null && session > 0 && pending.none { it.session == session })
            val json = JSONObject(serialized)
            val file = File(json.getString("file")).canonicalFile
            val root = File(app.cacheDir, "reader-exports").canonicalFile
            check(file.parentFile?.parentFile == root && file.isFile && file.length() > 0)
            val ids = json.getJSONArray("chapters")
            PendingEreaderExport(
                session,
                ExportScreenLocation(
                    json.optLong("mangaId").takeIf { !json.isNull("mangaId") },
                    List(ids.length()) { ids.getLong(it) },
                    ChapterExportSource.valueOf(json.getString("source")),
                    nativeOnly = false,
                ),
                EreaderExportResult(file, json.optBoolean("cropSkipped")),
                ExportFormat.valueOf(json.getString("format")),
            )
        }.getOrNull()
        if (legacy == null) {
            preferences.edit().remove("prepared").apply()
            return pending
        }
        val restored = runCatching { pendingStore.keep(legacy) }.getOrDefault(legacy)
        if (restored != legacy) preferences.edit().remove("prepared").apply()
        return (pending + restored).sortedByDescending { it.session }
    }

    private fun legacySession(serialized: String): Int? =
        runCatching { JSONObject(serialized).getInt("session") }.getOrNull()
}
