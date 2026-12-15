package eu.kanade.tachiyomi.ui.converter

import android.app.Application
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import com.hippo.unifile.UniFile
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.ReadingDirection
import dev.nooir.mangabridge.preservedEpubPage
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.ai.AiOutput
import eu.kanade.tachiyomi.data.download.ai.LocalAiScale
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import eu.kanade.tachiyomi.ui.export.AndroidBookStorageFull
import eu.kanade.tachiyomi.ui.export.CompanionBook
import eu.kanade.tachiyomi.ui.export.CompanionBookClient
import eu.kanade.tachiyomi.ui.export.CompanionBookConnectionLost
import eu.kanade.tachiyomi.ui.export.CompanionBookStorageFull
import eu.kanade.tachiyomi.ui.export.CompanionBookUnavailable
import eu.kanade.tachiyomi.ui.export.asAndroidBookStorageFailure
import eu.kanade.tachiyomi.ui.export.bookSourceSize
import eu.kanade.tachiyomi.ui.export.requireBookWorkspaceSpace
import eu.kanade.tachiyomi.ui.export.safeExportTitle
import eu.kanade.tachiyomi.ui.export.savePreparedExport
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.upscale.ReaderPageUpscaler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.updateAndGet
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.core.metro.AppCoroutineScope
import okio.Buffer
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.util.UUID

internal enum class ConverterBackend { LOCAL, COMPANION }

internal data class ConverterOptions(
    val backend: ConverterBackend,
    val localScale: LocalAiScale,
    val format: ExportFormat,
)

internal data class ConverterFolder(val uri: Uri, val name: String)

internal data class ConverterResult(val name: String, val output: String? = null, val issue: ConversionIssue? = null)

internal data class ConverterProgress(
    val file: String,
    val index: Int,
    val files: Int,
    val page: Int = 0,
    val pages: Int = 0,
    val saving: Boolean = false,
)

internal data class ConverterState(
    val inputs: List<ConverterInput> = emptyList(),
    val folder: ConverterFolder? = null,
    val loading: Boolean = false,
    val folderIssue: ConversionIssue? = null,
    val progress: ConverterProgress? = null,
    val results: List<ConverterResult> = emptyList(),
    val cancelling: Boolean = false,
    val cancelled: Boolean = false,
    val session: Int = 0,
    val background: Boolean = false,
    val backgroundError: Boolean = false,
)

@Inject
@SingleIn(AppScope::class)
class FileConverter(
    context: Context,
    private val readerPreferences: ReaderPreferences,
    private val readerPageUpscaler: ReaderPageUpscaler,
    private val companion: CompanionBookClient,
    @AppCoroutineScope private val scope: CoroutineScope,
) {
    private val app = context.applicationContext as Application
    private val resolver = app.contentResolver
    private val preferences = app.getSharedPreferences("file_converter", Application.MODE_PRIVATE)
    private val mutableState = MutableStateFlow(ConverterState())
    internal val state = mutableState.asStateFlow()
    internal val supportsLocal: Boolean get() = readerPageUpscaler.isLocalGpuSupported()
    private var conversion: Job? = null

    init {
        scope.launch(Dispatchers.IO) {
            val savedUri = preferences.getString("output_uri", null)?.let(Uri::parse)
            val folder = savedUri?.takeIf(::hasFolderPermission)?.let(::describeFolder)
            mutableState.update { if (it.folder == null && it.folderIssue == null) it.copy(folder = folder) else it }
        }
    }

    internal fun add(uris: List<Uri>) {
        if (uris.isEmpty() || state.value.progress != null || state.value.loading) return
        mutableState.update { it.copy(loading = true, results = emptyList(), cancelled = false) }
        scope.launch(Dispatchers.IO) {
            try {
                val files = uris.distinct().map { uri ->
                    runCatching { resolver.converterInput(uri) }.getOrElse {
                        ConverterInput(uri, uri.lastPathSegment.orEmpty(), null)
                    }
                }
                mutableState.update { current -> current.copy(inputs = (current.inputs + files).distinctBy { it.uri }) }
            } finally {
                mutableState.update { it.copy(loading = false) }
            }
        }
    }

    internal fun remove(uri: Uri) {
        if (state.value.progress != null) return
        mutableState.update {
            it.copy(
                inputs = it.inputs.filterNot { input ->
                    input.uri == uri
                },
                results = emptyList(),
                cancelled = false,
            )
        }
    }

    internal fun useFolder(uri: Uri) {
        if (state.value.progress != null || state.value.loading) return
        mutableState.update { it.copy(loading = true, folderIssue = null) }
        scope.launch(Dispatchers.IO) {
            try {
                resolver.takePersistableUriPermission(
                    uri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
                val folder = describeFolder(uri)
                preferences.edit().putString("output_uri", uri.toString()).apply()
                mutableState.update { it.copy(folder = folder, folderIssue = null) }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                mutableState.update { it.copy(folderIssue = ConversionIssue.FOLDER) }
            } finally {
                mutableState.update { it.copy(loading = false) }
            }
        }
    }

    internal fun start(options: ConverterOptions, background: Boolean) {
        val snapshot = state.value
        val folder = snapshot.folder ?: return
        val inputs = snapshot.inputs.filter { it.type != null }
        val first = inputs.firstOrNull() ?: return
        if (snapshot.loading || snapshot.progress != null ||
            (options.backend == ConverterBackend.LOCAL && !supportsLocal)
        ) {
            return
        }
        mutableState.update {
            it.copy(
                progress = ConverterProgress(first.name, 1, inputs.size),
                results = emptyList(),
                cancelled = false,
                session = snapshot.session + 1,
                backgroundError = false,
            )
        }
        val job = scope.launch(Dispatchers.IO, start = CoroutineStart.LAZY) {
            val remoteModel = readerPreferences.remoteAiModel.get()
            inputs.forEachIndexed { index, input ->
                ensureActive()
                mutableState.update { it.copy(progress = ConverterProgress(input.name, index + 1, inputs.size)) }
                val result = if (options.backend == ConverterBackend.COMPANION) {
                    convertOnPc(input, folder, options.format, remoteModel.companionModelName)
                } else {
                    convert(input, folder, options.format) { image, output, page, pages, destination ->
                        mutableState.update {
                            it.copy(progress = ConverterProgress(input.name, index + 1, inputs.size, page, pages))
                        }
                        readerPageUpscaler.upscaleForDownload(
                            Buffer().write(image),
                            output,
                            destination,
                            options.localScale,
                        )
                        ensureActive()
                        val info = MangaImageDecoding.readInfo(destination::inputStream)
                        check(info?.mime == if (output == AiOutput.PNG) "image/png" else "image/jpeg")
                        destination
                    }
                }
                mutableState.update { it.copy(results = it.results + result) }
            }
        }
        conversion = job
        job.invokeOnCompletion { failure ->
            mutableState.update {
                it.copy(
                    progress = null,
                    cancelling = false,
                    cancelled = failure is CancellationException,
                    background = false,
                )
            }
        }
        if (background) startBackground()
        job.start()
    }

    internal fun startBackground() {
        val snapshot = state.value
        if (snapshot.progress == null || snapshot.background || snapshot.cancelling) return
        val active = mutableState.updateAndGet {
            if (it.progress == null) it else it.copy(background = true, backgroundError = false)
        }
        if (active.progress == null) return
        try {
            FileConversionService.start(app, snapshot.session)
        } catch (e: RuntimeException) {
            backgroundFailed(snapshot.session, e)
        }
    }

    internal fun backgroundFailed(session: Int, error: RuntimeException) {
        logcat(LogPriority.WARN, error) { "Could not start background conversion" }
        mutableState.update {
            if (it.session == session && it.progress != null) {
                it.copy(background = false, backgroundError = true)
            } else {
                it
            }
        }
    }

    internal fun cancel(session: Int = state.value.session) {
        val snapshot = state.value
        if (snapshot.session != session || snapshot.progress == null) return
        mutableState.update { if (it.progress == null) it else it.copy(cancelling = true) }
        conversion?.cancel()
    }

    private suspend fun convertOnPc(
        input: ConverterInput,
        folder: ConverterFolder,
        format: ExportFormat,
        model: String,
    ): ConverterResult {
        val title = safeExportTitle(input.name.substringBeforeLast('.')).take(120)
        val kind = checkNotNull(input.type).let { if (it == ConverterInputType.COMIC) "ARCHIVE" else it.name }
        val key = "pc:${input.uri}:$model:${format.name}"
        try {
            if (!hasFolderPermission(folder.uri)) throw ConversionException(ConversionIssue.FOLDER)
            val previous = preferences.getString(key, null)?.let {
                runCatching { Json.decodeFromString<CompanionBook>(it) }.getOrNull()
            }
            val ready = if (previous != null && companion.stillReady(previous)) {
                previous
            } else {
                companion.convert(input.uri, title, kind, format, model) { page, pages ->
                    mutableState.update { it.copy(progress = it.progress?.copy(page = page, pages = pages)) }
                }.also { preferences.edit().putString(key, Json.encodeToString(it)).apply() }
            }
            currentCoroutineContext().ensureActive()
            mutableState.update { it.copy(progress = it.progress?.copy(saving = true)) }
            val target = createDestination(folder, title)
            companion.save(ready, target, destinationIsNew = true) {}
            val name = resolver.converterDocumentName(target) ?: "$title - IA.epub"
            preferences.edit().remove(key).apply()
            companion.release(ready)
            return ConverterResult(input.name, output = name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Companion file conversion failed" }
            val issue = when (val failure = e.asAndroidBookStorageFailure()) {
                is ConversionException -> failure.issue
                is CompanionBookUnavailable -> ConversionIssue.COMPANION
                is CompanionBookStorageFull -> ConversionIssue.PC_STORAGE_FULL
                is CompanionBookConnectionLost -> ConversionIssue.PC_CONNECTION_LOST
                is AndroidBookStorageFull -> ConversionIssue.ANDROID_STORAGE_FULL
                else -> if (preferences.contains(key)) ConversionIssue.PC_SAVE else ConversionIssue.FAILED
            }
            return ConverterResult(input.name, issue = issue)
        }
    }

    private suspend fun convert(
        input: ConverterInput,
        folder: ConverterFolder,
        format: ExportFormat,
        upscale: suspend (ByteArray, AiOutput, Int, Int, File) -> File,
    ): ConverterResult {
        val job = currentCoroutineContext()
        val work = File(app.cacheDir, "file-converter-${UUID.randomUUID()}")
        val type = checkNotNull(input.type)
        var writtenDocument: Uri? = null
        val title = safeExportTitle(input.name.substringBeforeLast('.'))
        try {
            if (!hasFolderPermission(folder.uri)) throw ConversionException(ConversionIssue.FOLDER)
            requireBookWorkspaceSpace(app.cacheDir, maxOf(resolver.bookSourceSize(input.uri), 1L))
            check(work.mkdir())
            val source = File(work, "source")
            val output = File(work, "converted.epub")
            checkNotNull(resolver.openInputStream(input.uri)).use { data ->
                source.outputStream().use { data.copyToChecked(it, job::ensureActive, MAX_CONVERTER_FILE_BYTES) }
            }
            if (type == ConverterInputType.EPUB) {
                upscaleEpub(source, output, job::ensureActive) { archive, entry, imageFormat, page, pages ->
                    val bytes = archive.getInputStream(entry).use { it.readConverterImage(job::ensureActive) }
                    upscale(bytes, imageFormat, page, pages, File(work, "image.${imageFormat.extension}"))
                }
            } else {
                val images = mutableListOf<File>()
                forEachConverterPage(source, type, job::ensureActive) { bytes, page, pages ->
                    images.add(upscale(bytes, AiOutput.JPEG, page, pages, File(work, "$page.jpg")))
                }
                check(images.isNotEmpty())
                val pages = images.asSequence().map { image ->
                    job.ensureActive()
                    preservedEpubPage(title, image::inputStream, false, work, job::ensureActive).also { image.delete() }
                }
                output.outputStream().buffered().use { stream ->
                    BookArchiveWriter.write(
                        format,
                        pages,
                        stream,
                        ExtendedMetadata(title, direction = ReadingDirection.LEFT_TO_RIGHT),
                    )
                }
            }

            job.ensureActive()
            mutableState.update { it.copy(progress = it.progress?.copy(saving = true)) }
            writtenDocument = createDestination(folder, title)
            savePreparedExport(app, output, writtenDocument, destinationIsNew = true) {}
            val name = resolver.converterDocumentName(writtenDocument) ?: "$title - IA.epub"
            writtenDocument = null
            return ConverterResult(input.name, output = name)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "File conversion failed" }
            val issue = when (val failure = e.asAndroidBookStorageFailure()) {
                is AndroidBookStorageFull -> ConversionIssue.ANDROID_STORAGE_FULL
                is ConversionException -> failure.issue
                else -> ConversionIssue.FAILED
            }
            return ConverterResult(input.name, issue = issue)
        } finally {
            writtenDocument?.let { runCatching { DocumentsContract.deleteDocument(resolver, it) } }
            work.deleteRecursively()
        }
    }

    private fun createDestination(folder: ConverterFolder, title: String): Uri {
        val target = UniFile.fromUri(app, folder.uri) ?: throw ConversionException(ConversionIssue.FOLDER)
        val existing = target.listFiles().orEmpty().mapTo(HashSet()) { it.name.orEmpty().lowercase() }
        val base = "$title - IA"
        val name = generateSequence(1) { it + 1 }
            .map { if (it == 1) "$base.epub" else "$base ($it).epub" }
            .first { it.lowercase() !in existing }
        val tree = DocumentsContract.buildDocumentUriUsingTree(
            folder.uri,
            DocumentsContract.getTreeDocumentId(folder.uri),
        )
        return DocumentsContract.createDocument(resolver, tree, ExportFormat.EPUB.mime, name)
            ?: throw ConversionException(ConversionIssue.FOLDER)
    }

    private fun hasFolderPermission(uri: Uri): Boolean =
        resolver.persistedUriPermissions.any { it.uri == uri && it.isWritePermission }

    private fun describeFolder(uri: Uri): ConverterFolder {
        val tree = DocumentsContract.getTreeDocumentId(uri)
        val label = resolver.converterDocumentName(DocumentsContract.buildDocumentUriUsingTree(uri, tree))
        return ConverterFolder(uri, label ?: tree.substringAfterLast(':').substringAfterLast('/'))
    }
}
