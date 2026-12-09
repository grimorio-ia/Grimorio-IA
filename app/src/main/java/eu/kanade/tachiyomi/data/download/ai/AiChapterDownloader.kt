package eu.kanade.tachiyomi.data.download.ai

import android.app.Application
import android.graphics.BitmapFactory
import com.hippo.unifile.UniFile
import eu.kanade.domain.chapter.model.toSChapter
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.download.ProtectedChapter
import eu.kanade.tachiyomi.data.download.QueuedChapterFile
import eu.kanade.tachiyomi.data.download.downloadComicInfo
import eu.kanade.tachiyomi.data.download.sourceRequest
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.upscale.ReaderPageUpscaler
import eu.kanade.tachiyomi.ui.reader.upscale.RemotePageUpscaler
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import logcat.LogPriority
import mihon.app.di.appGraph
import mihon.core.archive.archiveReader
import okio.buffer
import okio.source
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.core.common.util.system.logcat
import tachiyomi.core.metadata.comicinfo.COMIC_INFO_FILE
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.i18n.MR
import java.io.File
import java.io.IOException
import java.io.InputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs

internal class AiChapterDownloader(
    private val app: Application,
    private val queue: AiDownloadQueue,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
    private val provider: DownloadProvider,
    private val cache: DownloadCache,
    private val downloadManager: DownloadManager,
    private val sourceManager: SourceManager,
    private val readerPreferences: ReaderPreferences,
    private val readerUpscaler: ReaderPageUpscaler,
    private val network: NetworkHelper,
    private val chapterCache: ChapterCache,
) {
    private val workRoot = File(app.noBackupFilesDir, "ai-download-work")
    private val pageCache = File(app.cacheDir, "ai-download-pages")

    suspend fun download(task: AiDownloadTask): Boolean {
        check(task.settings.remote || task.settings.scale == LOCAL_GPU_SCALE) { "Unsupported local GPU scale" }
        val manga = requireNotNull(getManga.await(task.mangaId))
        val chapter = requireNotNull(getChapter.await(task.chapterId))
        check(chapter.mangaId == manga.id)
        val source = sourceManager.getOrStub(manga.source)
        val original = provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.title, source)
        val workspace = File(workRoot, task.id).apply { mkdirs() }
        val context = currentCoroutineContext()
        val checkActive = { context.ensureActive() }
        val originals = prepareOriginals(task, workspace, original, source as? HttpSource, chapter, checkActive)
        val comicInfoFile = File(workspace, COMIC_INFO_FILE)
        if (!comicInfoFile.isFile && source is HttpSource) {
            val graph = app.appGraph
            comicInfoFile.writeBytes(
                downloadComicInfo(manga, chapter, source, graph.getCategories, graph.getTracks, graph.xml),
            )
        }
        val comicInfo = comicInfoFile.takeIf(File::isFile)
        val (enhanced, pipeline) = enhance(task, originals, workspace)
        val metadata = File(workspace, AiCbz.SETTINGS_ENTRY).apply {
            writeText(Json.encodeToString(AiArchiveMetadata(task.settings, pipeline, originals.size)))
        }
        val entries =
            enhanced + listOfNotNull(comicInfo?.let { COMIC_INFO_FILE to it }) + (AiCbz.SETTINGS_ENTRY to metadata)
        val cbz = File(workspace, "enhanced.cbz")
        report(task, AiStage.ARCHIVING)
        AiCbz.write(cbz, entries, checkActive)
        report(task, AiStage.VALIDATING)
        AiCbz.validate(cbz, entries, checkActive)

        val directory = checkNotNull(provider.aiChapterDirectory(manga, chapter, source, create = true))
        val previousGeneration = directory.aiArchives().firstOrNull()?.name?.substringBefore('-')?.toLongOrNull() ?: 0L
        val generation = maxOf(System.currentTimeMillis(), previousGeneration + 1).toString().padStart(16, '0')
        val archiveName = "$generation-${task.id}.cbz"
        val enhancedPending = stageArchive(cbz, directory, task.id, checkActive)
        var originalPending: UniFile? = null
        var publicationAttempted = false
        try {
            val originalName = provider.getChapterDirName(chapter.name, chapter.scanlator, chapter.url)
            val mangaDir = provider.getMangaDir(manga.title, source).getOrThrow()
            if (task.settings.keepOriginal && original == null &&
                downloadManager.getQueuedDownloadOrNull(chapter.id) == null
            ) {
                val originalEntries = originals.mapIndexed { index, file ->
                    val mime = imageInfo(file).mime
                    val extension = mime.substringAfter('/').replace("jpeg", "jpg")
                    pageName(index, extension) to file
                } + listOfNotNull(comicInfo?.let { COMIC_INFO_FILE to it })
                val originalCbz = File(workspace, "original.cbz")
                AiCbz.write(originalCbz, originalEntries, checkActive)
                AiCbz.validate(originalCbz, originalEntries, checkActive)
                originalPending = stageArchive(originalCbz, mangaDir, task.id, checkActive)
            }
            val originalNames = provider.getValidChapterDirNames(chapter.name, chapter.scanlator, chapter.url)
            checkActive()
            val savedOriginal = queue.publishIfActive(task) {
                publicationAttempted = true
                check(enhancedPending.renameTo(archiveName)) { "Unable to publish the enhanced CBZ" }
                val enhancedFile =
                    checkNotNull(directory.findFile(archiveName)) { "The storage provider changed the CBZ name" }
                check(enhancedFile.isFile)
                val existing = originalNames.firstNotNullOfOrNull(mangaDir::findFile)
                val published = originalPending?.takeIf { existing == null }?.renameTo("$originalName.cbz") == true
                val files = listOfNotNull(
                    enhancedFile,
                    if (published) mangaDir.findFile("$originalName.cbz") else null,
                ).map { file -> QueuedChapterFile(manga.id, chapter.id, file.uri.toString(), file.lastModified()) }
                queue.recordPublishedFiles(task, files)
                if (!task.settings.keepOriginal && existing != null && existing.uri == original?.uri &&
                    !existing.delete()
                ) {
                    error("The enhanced CBZ was saved, but the storage provider refused to remove the original")
                }
                if (originalPending != null && existing == null && !published) {
                    error("The enhanced CBZ was saved, but the storage provider refused the original CBZ")
                }
                directory.aiArchives().filter { it.name != archiveName }.forEach { it.delete() }
                published
            } ?: throw kotlinx.coroutines.CancellationException("AI download changed before publication")
            if (savedOriginal) cache.addChapter(originalName, mangaDir, manga)
            val originalAvailable = provider.findChapterDir(
                chapter.name,
                chapter.scanlator,
                chapter.url,
                manga.title,
                source,
            ) != null
            if (!originalAvailable && original != null) cache.removeChapter(chapter, manga)
            cache.addChapter(originalName, mangaDir, manga, enhanced = true)
            report(task, AiStage.COMPLETE, originals.size, originals.size)
            return originalAvailable
        } catch (e: Exception) {
            if (publicationAttempted) cache.invalidateCache()
            throw e
        } finally {
            // SAF implementations can mutate the UniFile after rename.
            directory.findFile("${task.id}.partial.tmp")?.delete()
            provider.findMangaDir(manga.title, source)?.findFile("${task.id}.partial.tmp")?.delete()
        }
    }

    private suspend fun prepareOriginals(
        task: AiDownloadTask,
        workspace: File,
        original: UniFile?,
        source: HttpSource?,
        chapter: Chapter,
        checkActive: () -> Unit,
    ): List<File> {
        val complete = File(workspace, "original-count")
        val saved = complete.takeIf(File::isFile)?.readText()?.toIntOrNull()
        fun pageFile(index: Int) = File(workspace, "original-$index")
        if (saved != null && saved > 0 && (0 until saved).all { pageFile(it).length() > 0 }) {
            return List(saved, ::pageFile)
        }
        val comicInfo = File(workspace, COMIC_INFO_FILE)
        fun prepareManifest(identity: String) {
            val fingerprint = identity.byteInputStream().use { it.sha256() }
            val manifest = File(workspace, "original-identity")
            if (manifest.takeIf(File::isFile)?.readText() != fingerprint) {
                workspace.listFiles().orEmpty().filter { it.name.startsWith("original-") }.forEach { it.delete() }
                check(!manifest.exists()) { "Unable to clear a stale source manifest" }
                comicInfo.delete()
                val pending = File(workspace, "identity.partial").apply { writeText(fingerprint) }
                check(pending.renameTo(manifest)) { "Unable to save the source manifest" }
            }
        }

        suspend fun stage(count: Int, open: suspend (Int) -> InputStream) {
            check(count > 0) { "Empty chapter" }
            repeat(count) { index ->
                report(task, AiStage.ORIGINALS, index, count)
                val destination = pageFile(index)
                if (!destination.isFile) {
                    val pending = File(workspace, "source.partial")
                    open(index).use { input ->
                        pending.outputStream().use { input.copyToChecked(it, checkActive, MAX_SOURCE_BYTES) }
                    }
                    check(MangaImageDecoding.readInfo(pending::inputStream) != null) {
                        app.stringResource(MR.strings.ai_download_unreadable_page, index + 1)
                    }
                    check(pending.renameTo(destination)) { "Unable to save source page" }
                }
            }
            report(task, AiStage.ORIGINALS, count, count)
            val marker = File(workspace, "count.partial").apply { writeText(count.toString()) }
            check(marker.renameTo(complete)) { "Unable to save source manifest" }
        }
        when {
            original?.isFile == true -> {
                prepareManifest("${original.uri}|${original.length()}|${original.lastModified()}")
                val archive = original.archiveReader(app)
                val loader = ArchivePageLoader(archive)
                try {
                    archive.useEntries { entries ->
                        entries.firstOrNull {
                            it.isFile && it.name.substringAfterLast('/').equals(COMIC_INFO_FILE, true)
                        }
                            ?.let { archive.getInputStream(it.name) }
                            ?.use { input -> comicInfo.outputStream().use { input.copyToChecked(it, checkActive) } }
                    }
                    val pages = loader.getPages()
                    stage(pages.size) { pages[it].openStream() }
                } finally {
                    loader.recycle()
                }
            }
            original?.isDirectory == true -> {
                val pages = original.listFiles().orEmpty()
                    .filter { it.isFile && ImageUtil.isImage(it.name) { it.openInputStream() } }
                    .sortedBy { it.name }
                prepareManifest(pages.joinToString("\n") { "${it.uri}|${it.length()}|${it.lastModified()}" })
                original.findFile(COMIC_INFO_FILE)?.openInputStream()?.use { input ->
                    comicInfo.outputStream().use { input.copyToChecked(it, checkActive) }
                }
                stage(pages.size) { pages[it].openInputStream() }
            }
            else -> {
                checkNotNull(source) { "Source extension is unavailable" }
                suspend fun fetchOriginals(protectedChapter: ProtectedChapter?) {
                    val pages = try {
                        protectedChapter.sourceRequest { source.getPageList(chapter.toSChapter()) }
                    } catch (e: IOException) {
                        throw AiConnectionLost(e.message)
                    }
                    prepareManifest(pages.joinToString("\n") { "${it.index}|${it.url}|${it.imageUrl}" })
                    stage(pages.size) { index ->
                        try {
                            val page = pages[index]
                            if (page.imageUrl.isNullOrBlank()) {
                                page.imageUrl = protectedChapter.sourceRequest { source.getImageUrl(page) }
                            }
                            val imageUrl = checkNotNull(page.imageUrl)
                            if (chapterCache.isImageInCache(imageUrl)) {
                                chapterCache.getImageFile(imageUrl).inputStream()
                            } else {
                                protectedChapter.sourceRequest { source.getImage(page) }.body.byteStream()
                            }
                        } catch (e: IOException) {
                            throw AiConnectionLost(e.message)
                        }
                    }
                }
                if (task.protectedMode) {
                    app.appGraph.protectedDownloads.chapter(source, ::fetchOriginals)
                } else {
                    fetchOriginals(null)
                }
            }
        }
        return List(checkNotNull(complete.readText().toIntOrNull()), ::pageFile)
    }

    private suspend fun enhance(
        task: AiDownloadTask,
        sources: List<File>,
        workspace: File,
    ): Pair<List<Pair<String, File>>, String?> {
        val settings = task.settings
        val remote = if (settings.remote) {
            RemotePageUpscaler(
                app,
                readerPreferences,
                network,
                settings.output.extension,
            )
        } else {
            null
        }
        val endpoint = if (remote != null) {
            runInterruptible { remote.downloadEndpoint() } ?: throw AiConnectionLost()
        } else {
            check(readerUpscaler.isLocalGpuSupported()) { "Local GPU is unavailable" }
            null
        }
        val pipeline = if (remote == null) readerUpscaler.localGpuIdentity() else endpoint?.pipeline
        val context = currentCoroutineContext()
        val output = arrayOfNulls<Pair<String, File>>(sources.size)
        val missing = mutableListOf<PendingPage>()
        val pendingOutput = File(workspace, "enhanced.partial")
        var remoteInFlight = false

        fun accept(page: PendingPage) {
            context.ensureActive()
            check(pendingOutput.length() in 1L..MAX_RESULT_BYTES) { "Invalid AI image size" }
            val extension = validateOutput(page.original, pendingOutput, settings)
            val destination = File(workspace, "ai-${page.index}-${page.key}.$extension")
            check(pendingOutput.renameTo(destination)) { "Unable to save the AI result" }
            output[page.index] = pageName(page.index, extension) to destination
            if (settings.reuse && pipeline != null) cacheOutput(page.key, extension, destination)
        }

        try {
            sources.forEachIndexed { index, file ->
                val sourceHash = file.inputStream().use { it.sha256 { context.ensureActive() } }
                val identity = listOf(
                    1,
                    pipeline,
                    settings.remote,
                    settings.model,
                    settings.width,
                    settings.output,
                    sourceHash,
                ).joinToString("|")
                val key = identity.byteInputStream().use { it.sha256() }
                val page = PendingPage(index, file, key)
                val reused = if (pipeline != null) reuseOutput(page, settings, workspace) else null
                if (reused != null) {
                    output[index] = reused
                } else {
                    missing += page
                }
            }
            var done = sources.size - missing.size
            if (remote != null && endpoint != null) {
                val config = ReaderPreferences.RemoteAiConfig(settings.model, settings.width)
                val pageLimit = if (settings.wholeChapter) Int.MAX_VALUE else MAX_BATCH_PAGES
                for (batch in batches(missing, pageLimit)) {
                    report(task, AiStage.PROCESSING, done, sources.size)
                    val upload = batch.map { page ->
                        remote.prepareChapterUploadPage(page.index, page.original.readBytes()) ?: run {
                            val reason = remote.consumeLastErrorMessage()
                            logcat(LogPriority.WARN) { "Remote AI input page ${page.index + 1}: $reason" }
                            File(workspace, "original-count").delete()
                            page.original.delete()
                            error(app.stringResource(MR.strings.ai_download_unreadable_page, page.index + 1))
                        }
                    }
                    val metadata = RemotePageUpscaler.ChapterJobMetadata(task.title, task.chapter, sources.size)
                    remoteInFlight = true
                    val job = remoteCall(remote) { remote.startDownloadBatch(endpoint, upload, metadata, config) }
                        ?: remoteFailure(remote)
                    val pagesByIndex = batch.associateBy { it.index }
                    receiveAiDownloadBatch(
                        pageIndexes = pagesByIndex.keys,
                        receiveWhileProcessing = settings.receiveWhileProcessing,
                        readStatus = {
                            val status = remoteCall(remote) { remote.downloadBatchStatus(job) } ?: remoteFailure(remote)
                            if (status.completed) {
                                remoteInFlight = false
                            } else {
                                report(task, AiStage.PROCESSING, done, sources.size)
                            }
                            status
                        },
                        receive = { index ->
                            val bytes = receivePage(remote, job, index) {
                                report(task, AiStage.RECEIVING, done, sources.size)
                            }
                            pendingOutput.writeBytes(bytes)
                            accept(pagesByIndex.getValue(index))
                            report(task, AiStage.RECEIVING, ++done, sources.size)
                        },
                    )
                }
            } else {
                for (page in missing) {
                    report(task, AiStage.PROCESSING, done, sources.size)
                    page.original.source().buffer().use {
                        readerUpscaler.upscaleForDownload(it, settings.output, pendingOutput)
                    }
                    report(task, AiStage.RECEIVING, done, sources.size)
                    accept(page)
                    done++
                }
            }
        } finally {
            if (remoteInFlight && remote != null && endpoint != null) {
                withContext(NonCancellable + Dispatchers.IO) { remote.stopDownloadBatch(endpoint) }
            }
        }
        return output.map { checkNotNull(it) } to pipeline
    }

    private fun batches(pages: List<PendingPage>, pageLimit: Int): Sequence<List<PendingPage>> = sequence {
        val batch = mutableListOf<PendingPage>()
        var bytes = 0L
        for (page in pages) {
            val size = page.original.length()
            if (batch.isNotEmpty() && (batch.size == pageLimit || bytes + size > MAX_BATCH_SOURCE_BYTES)) {
                yield(batch.toList())
                batch.clear()
                bytes = 0L
            }
            batch += page
            bytes += size
        }
        if (batch.isNotEmpty()) yield(batch.toList())
    }

    private suspend fun receivePage(
        remote: RemotePageUpscaler,
        job: RemotePageUpscaler.StartedChapterJob,
        index: Int,
        receiving: () -> Unit,
    ): ByteArray {
        repeat(1200) {
            when (val result = remoteCall(remote) { remote.fetchChapterPage(job, index) { receiving() } }) {
                is RemotePageUpscaler.ChapterPageFetchResult.Ready -> return result.bytes.also { receiving() }
                is RemotePageUpscaler.ChapterPageFetchResult.Pending -> delay(500)
                is RemotePageUpscaler.ChapterPageFetchResult.Failed -> remoteFailure(remote, result.message)
                RemotePageUpscaler.ChapterPageFetchResult.Cancelled -> throw AiConnectionLost()
            }
        }
        error("Timed out waiting for a Companion page")
    }

    private fun remoteFailure(
        remote: RemotePageUpscaler,
        message: String? = remote.consumeLastErrorMessage(),
    ): Nothing {
        if (remote.downloadConnectionLost) throw AiConnectionLost(message)
        error(message ?: "Companion did not produce an image")
    }

    private suspend fun <T> remoteCall(remote: RemotePageUpscaler, call: () -> T): T = coroutineScope {
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { remote.cancelDownloadCall() }
            launch(Dispatchers.IO) {
                if (!continuation.isActive) return@launch
                try {
                    continuation.resume(call())
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        }
    }

    private fun reuseOutput(page: PendingPage, settings: AiDownloadSettings, workspace: File): Pair<String, File>? {
        for (extension in listOf("jpg", "png", "webp")) {
            val checkpoint = File(workspace, "ai-${page.index}-${page.key}.$extension")
            val shared = File(pageCache, "${page.key}.$extension")
            val file = when {
                checkpoint.isFile -> checkpoint
                settings.reuse && shared.isFile -> shared
                else -> continue
            }
            if (runCatching { validateOutput(page.original, file, settings) }.getOrNull() == extension) {
                if (file == shared) {
                    shared.copyTo(checkpoint, overwrite = true)
                    shared.setLastModified(System.currentTimeMillis())
                }
                return pageName(page.index, extension) to checkpoint
            }
            file.delete()
        }
        return null
    }

    private fun cacheOutput(key: String, extension: String, file: File) {
        runCatching {
            pageCache.mkdirs()
            val cached = File(pageCache, "$key.$extension")
            val pending = File(pageCache, "page.partial")
            file.copyTo(pending, overwrite = true)
            if (!pending.renameTo(cached)) pending.delete()
            val files = pageCache.listFiles().orEmpty().sortedBy { it.lastModified() }
            var bytes = files.sumOf { it.length() }
            for (entry in files) {
                if (bytes <= MAX_CACHE_BYTES) break
                val size = entry.length()
                if (entry.delete()) bytes -= size
            }
        }
    }

    private fun validateOutput(original: File, output: File, settings: AiDownloadSettings): String {
        val source = checkNotNull(MangaImageDecoding.readInfo(original::inputStream)) { "Unsupported source image" }
        val result = imageInfo(output)
        check(!original.inputStream().use { it.sha256() }.equals(output.inputStream().use { it.sha256() })) {
            "The result contains the unchanged original"
        }
        val width = if (settings.width == 0) source.width.toLong() * settings.scale else settings.width.toLong()
        val height = (source.height * width + source.width / 2) / source.width
        check(result.width.toLong() == width && abs(result.height - height.coerceAtLeast(1)) <= 2) {
            "The AI image dimensions do not match the requested output"
        }
        val extension = when (result.mime) {
            "image/jpeg" -> "jpg"
            "image/png" -> "png"
            "image/webp" -> "webp"
            else -> error("Unsupported AI image format")
        }
        check(extension == settings.output.extension || (settings.remote && extension == "png"))
        val sample = generateSequence(1) { it * 2 }.first { maxOf(result.width, result.height) / it <= 2048 }
        val bitmap = BitmapFactory.decodeFile(output.path, BitmapFactory.Options().apply { inSampleSize = sample })
        checkNotNull(bitmap) { "The AI image cannot be decoded" }.recycle()
        return extension
    }

    private fun imageInfo(file: File): ImageInfo {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.path, options)
        check(options.outWidth > 0 && options.outHeight > 0) { "Invalid image" }
        return ImageInfo(options.outWidth, options.outHeight, checkNotNull(options.outMimeType))
    }

    private fun stageArchive(file: File, directory: UniFile, id: String, checkActive: () -> Unit): UniFile {
        val name = "$id.partial.tmp"
        directory.findFile(name)?.delete()
        val pending = checkNotNull(directory.createFile(name)) { "Unable to create the destination file" }
        try {
            file.inputStream().use { input -> pending.openOutputStream().use { input.copyToChecked(it, checkActive) } }
            val expected = file.inputStream().use { it.sha256(checkActive) }
            check(
                pending.openInputStream().use {
                    it.sha256(checkActive)
                } == expected,
            ) { "Storage copy failed validation" }
            return pending
        } catch (e: Exception) {
            pending.delete()
            throw e
        }
    }

    private fun report(task: AiDownloadTask, stage: AiStage, done: Int = 0, total: Int = 0) {
        queue.progress.value = AiProgress(task.id, stage, done, total)
    }

    fun cleanWorkspace(retain: Set<String>) {
        workRoot.listFiles().orEmpty().filter { it.name !in retain }.forEach { it.deleteRecursively() }
    }

    private data class PendingPage(val index: Int, val original: File, val key: String)
    private data class ImageInfo(val width: Int, val height: Int, val mime: String)

    companion object {
        private const val MAX_BATCH_PAGES = 4
        private const val MAX_BATCH_SOURCE_BYTES = 24L * 1024 * 1024
        private const val MAX_SOURCE_BYTES = 32L * 1024 * 1024
        private const val MAX_RESULT_BYTES = 128L * 1024 * 1024
        private const val MAX_CACHE_BYTES = 256L * 1024 * 1024

        private fun pageName(index: Int, extension: String) = "${(index + 1).toString().padStart(6, '0')}.$extension"
    }
}

internal class AiConnectionLost(message: String? = null) : IOException(message ?: "Companion is offline")
