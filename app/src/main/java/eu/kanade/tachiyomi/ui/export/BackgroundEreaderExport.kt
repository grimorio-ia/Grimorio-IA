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
import tachiyomi.i18n.MR
import java.io.File

@Serializable
internal data class ExportScreenLocation(
    val mangaId: Long?,
    val chapterIds: List<Long>,
    val initialSource: ChapterExportSource,
    val nativeOnly: Boolean,
) {
    fun screen(openPendingSession: Int? = null) =
        EreaderExportScreen(mangaId, chapterIds, initialSource, nativeOnly, openPendingSession)
}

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
        ANDROID_STORAGE_FULL -> MR.strings.reader_export_android_storage_full
        FOLDER_FAILED -> MR.strings.reader_export_save_folder_failed
        SAVE_FAILED -> MR.strings.reader_export_save_failed
        OCCUPIED -> MR.strings.reader_export_save_occupied
        PARTIAL -> MR.strings.reader_export_save_partial
    }
}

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
            PendingEreaderExport(session, location, null, format, remote, filename)
        } else {
            val result =
                createEreaderExport(app, book, profileId, format, options, mode, epubImageFormat) { current, total ->
                    progress(session, BackgroundExportProgress(BackgroundExportPhase.PREPARING, current, total))
                }
            PendingEreaderExport(session, location, result, format)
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
        return start(location, book.metadata.title, initial, BackgroundExportOutcome.FOLDER_FAILED) { session ->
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
                        PendingEreaderExport(session, location, null, format, result, filename),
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

    internal fun saveFile(location: ExportScreenLocation, pendingSession: Int, destination: Uri): Boolean {
        val prepared = state.value.pending.firstOrNull { it.session == pendingSession } ?: return false
        return start(
            location,
            prepared.filename,
            BackgroundExportProgress(BackgroundExportPhase.COPYING, total = 100),
            BackgroundExportOutcome.SAVE_FAILED,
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
        if (snapshot.progress != null) return false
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
        if (state.value.session != session || state.value.progress == null) return
        mutableState.update { it.copy(stopping = true) }
        task?.cancel()
    }

    private fun start(
        location: ExportScreenLocation,
        filename: String,
        initialProgress: BackgroundExportProgress,
        failure: BackgroundExportOutcome,
        operation: suspend (Int) -> Unit,
    ): Boolean {
        val previous = state.value
        if (previous.progress != null) return false
        val session = maxOf(
            previous.session,
            preferences.getInt("lastSession", 0),
            previous.pending.firstOrNull()?.session ?: 0,
        ) + 1
        preferences.edit().putInt("lastSession", session).apply()
        mutableState.value = BackgroundExportState(
            session = session,
            location = location,
            filename = filename,
            progress = initialProgress,
            pending = previous.pending,
        )
        val newTask = scope.launch(Dispatchers.Main.immediate, start = CoroutineStart.UNDISPATCHED) {
            try {
                try {
                    EreaderExportService.start(app, session)
                } catch (error: RuntimeException) {
                    logcat(LogPriority.WARN, error) { "Could not start background export service" }
                    serviceUnavailable(session)
                }
                operation(session)
            } catch (e: CancellationException) {
                mutableState.update { it.copy(outcome = BackgroundExportOutcome.CANCELLED) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Background e-reader export failed" }
                val outcome = when (e.asAndroidBookStorageFailure()) {
                    is CompanionBookUnavailable -> BackgroundExportOutcome.COMPANION_UNAVAILABLE
                    is CompanionBookStorageFull -> BackgroundExportOutcome.COMPANION_STORAGE_FULL
                    is AndroidBookStorageFull -> BackgroundExportOutcome.ANDROID_STORAGE_FULL
                    is ExportDestinationOccupied -> BackgroundExportOutcome.OCCUPIED
                    is ExportPartialFileRemains -> BackgroundExportOutcome.PARTIAL
                    else -> failure
                }
                mutableState.update { it.copy(outcome = outcome) }
            } finally {
                mutableState.update { it.copy(progress = null, stopping = false) }
            }
        }
        task = newTask
        return true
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
