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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import tachiyomi.i18n.MR
import java.io.File

internal data class ExportScreenLocation(
    val mangaId: Long?,
    val chapterIds: List<Long>,
    val initialSource: ChapterExportSource,
    val nativeOnly: Boolean,
) {
    fun screen() = EreaderExportScreen(mangaId, chapterIds, initialSource, nativeOnly)
}

internal enum class BackgroundExportPhase { PREPARING, SAVING_CHAPTERS, EXPORTING_CHAPTERS, COPYING, VERIFYING }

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
        FOLDER_FAILED -> MR.strings.reader_export_save_folder_failed
        SAVE_FAILED -> MR.strings.reader_export_save_failed
        OCCUPIED -> MR.strings.reader_export_save_occupied
        PARTIAL -> MR.strings.reader_export_save_partial
    }
}

internal data class PreparedBackgroundExport(val result: EreaderExportResult, val format: ExportFormat)

internal data class BackgroundExportState(
    val session: Int = 0,
    val location: ExportScreenLocation? = null,
    val filename: String? = null,
    val progress: BackgroundExportProgress? = null,
    val prepared: PreparedBackgroundExport? = null,
    val offerSave: Boolean = false,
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
) {
    private val app = context.applicationContext
    private val preferences = app.getSharedPreferences("ereader_background", Context.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(restorePrepared())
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
    ) = start(
        location,
        book.metadata.title,
        BackgroundExportProgress(BackgroundExportPhase.PREPARING, total = book.chapters.size),
        BackgroundExportOutcome.PREPARE_FAILED,
    ) { session ->
        val result = createEreaderExport(
            app,
            book,
            profileId,
            format,
            options,
            mode,
            epubImageFormat,
        ) { current, total ->
            progress(session, BackgroundExportProgress(BackgroundExportPhase.PREPARING, current, total))
        }
        val completed = state.value.copy(
            filename = result.file.name,
            prepared = PreparedBackgroundExport(result, format),
            offerSave = true,
            outcome = BackgroundExportOutcome.READY,
        )
        persistPrepared(completed)
        mutableState.value = completed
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
    ): Boolean {
        val initial = BackgroundExportProgress(BackgroundExportPhase.EXPORTING_CHAPTERS, total = book.chapters.size)
        return start(location, book.metadata.title, initial, BackgroundExportOutcome.FOLDER_FAILED) {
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

    internal fun saveFile(
        location: ExportScreenLocation,
        prepared: PreparedBackgroundExport,
        destination: Uri,
    ) = start(
        location,
        prepared.result.file.name,
        BackgroundExportProgress(BackgroundExportPhase.COPYING, total = 100),
        BackgroundExportOutcome.SAVE_FAILED,
        prepared,
    ) { session ->
        savePreparedExport(app, prepared.result.file, destination) {
            val phase = if (it.stage == ExportSaveStage.VERIFYING) {
                BackgroundExportPhase.VERIFYING
            } else {
                BackgroundExportPhase.COPYING
            }
            progress(session, BackgroundExportProgress(phase, it.percent, 100))
        }
        preferences.edit().remove("prepared").apply()
        mutableState.update { it.copy(outcome = BackgroundExportOutcome.SAVED) }
    }

    internal fun consumeSaveOffer(session: Int): Boolean {
        val work = state.value
        if (work.session != session || work.progress != null || !work.offerSave) return false
        mutableState.update { it.copy(offerSave = false) }
        return true
    }

    internal fun requestSave(session: Int) {
        mutableState.update {
            if (it.session == session && it.progress == null && it.prepared != null) {
                it.copy(offerSave = true)
            } else {
                it
            }
        }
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
        prepared: PreparedBackgroundExport? = null,
        operation: suspend (Int) -> Unit,
    ): Boolean {
        val previous = state.value
        if (previous.progress != null) return false
        val session = maxOf(previous.session, preferences.getInt("lastSession", 0)) + 1
        preferences.edit().putInt("lastSession", session).apply()
        val queued = BackgroundExportState(session, location, filename, initialProgress, prepared)
        mutableState.value = queued
        if (prepared != null) persistPrepared(queued)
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
                mutableState.update { it.copy(outcome = BackgroundExportOutcome.CANCELLED, offerSave = false) }
                throw e
            } catch (e: Exception) {
                logcat(LogPriority.WARN, e) { "Background e-reader export failed" }
                val outcome = when (e) {
                    is ExportDestinationOccupied -> BackgroundExportOutcome.OCCUPIED
                    is ExportPartialFileRemains -> BackgroundExportOutcome.PARTIAL
                    else -> failure
                }
                mutableState.update { it.copy(outcome = outcome, offerSave = false) }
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

    private fun persistPrepared(state: BackgroundExportState) {
        val location = state.location ?: return
        val prepared = state.prepared ?: return
        val json = JSONObject()
            .put("session", state.session)
            .put("file", prepared.result.file.absolutePath)
            .put("format", prepared.format.name)
            .put("cropSkipped", prepared.result.skippedMarginCrop)
            .put("mangaId", location.mangaId ?: JSONObject.NULL)
            .put("chapters", JSONArray(location.chapterIds))
            .put("source", location.initialSource.name)
        preferences.edit().putString("prepared", json.toString()).apply()
    }

    private fun restorePrepared(): BackgroundExportState {
        val serialized = preferences.getString("prepared", null) ?: return BackgroundExportState()
        val restored = runCatching {
            val json = JSONObject(serialized)
            val file = File(json.getString("file")).canonicalFile
            val root = File(app.cacheDir, "reader-exports").canonicalFile
            check(file.toPath().startsWith(root.toPath()) && file.isFile && file.length() > 0)
            val ids = json.getJSONArray("chapters")
            BackgroundExportState(
                session = json.getInt("session"),
                location = ExportScreenLocation(
                    json.optLong("mangaId").takeIf { !json.isNull("mangaId") },
                    List(ids.length()) { ids.getLong(it) },
                    ChapterExportSource.valueOf(json.getString("source")),
                    nativeOnly = false,
                ),
                filename = file.name,
                prepared = PreparedBackgroundExport(
                    EreaderExportResult(file, json.optBoolean("cropSkipped")),
                    ExportFormat.valueOf(json.getString("format")),
                ),
                outcome = BackgroundExportOutcome.READY,
            )
        }.getOrNull()
        if (restored == null) preferences.edit().remove("prepared").apply()
        return restored ?: BackgroundExportState()
    }
}
