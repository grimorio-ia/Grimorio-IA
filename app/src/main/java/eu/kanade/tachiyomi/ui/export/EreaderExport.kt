package eu.kanade.tachiyomi.ui.export

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import android.util.Xml
import com.hippo.unifile.UniFile
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.BookChapter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.GrayscalePng
import dev.nooir.bridge.NaturalPageOrder
import dev.nooir.bridge.NooirDeviceProfiles
import dev.nooir.bridge.ReadingDirection
import dev.nooir.bridge.SharpeningLevel
import dev.nooir.bridge.XtcCodec
import dev.nooir.bridge.XtcFormat
import dev.nooir.mangabridge.AndroidPageSource
import dev.nooir.mangabridge.MangaConversionOptions
import dev.nooir.mangabridge.isEreaderPageImage
import eu.kanade.tachiyomi.data.download.ai.AiCbz
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import eu.kanade.tachiyomi.data.download.ai.findAiArchive
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.util.storage.getUriCompat
import eu.kanade.tachiyomi.util.system.toShareIntent
import eu.kanade.tachiyomi.util.system.toast
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.app.di.appGraph
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.core.common.util.system.logcat
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import tachiyomi.i18n.MR
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.OutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal enum class ChapterExportSource { ORIGINAL, AI }

internal enum class EpubImageMode { OPTIMIZE, PRESERVE }

internal fun ExportFormat.isEpub(): Boolean = this == ExportFormat.EPUB || this == ExportFormat.EPUB2

internal data class ExportChapter(
    val title: String,
    val files: List<Uri>,
    val isAi: Boolean,
)

internal data class ExportBook(
    val metadata: ExtendedMetadata,
    val chapters: List<ExportChapter>,
    val missing: List<Chapter> = emptyList(),
    val manga: Manga? = null,
)

internal data class EreaderExportResult(val file: File, val skippedMarginCrop: Boolean)

internal data class EreaderExportPreview(val image: Bitmap, val skippedMarginCrop: Boolean = false)

internal const val CBZ_MIME = "application/vnd.comicbook+zip"

internal suspend fun findChapterFile(
    context: Context,
    manga: Manga,
    source: Source,
    chapter: Chapter,
    enhanced: Boolean,
): UniFile? {
    val provider = context.appGraph.downloadProvider
    return if (enhanced) {
        provider.findAiArchive(manga.title, chapter.name, chapter.scanlator, chapter.url, source)
    } else {
        provider.findChapterDir(chapter.name, chapter.scanlator, chapter.url, manga.title, source)
    }
}

internal fun UniFile.chapterPages(): List<UniFile> = listFiles().orEmpty()
    .filter { it.isFile && isEreaderPageImage(it.name.orEmpty()) }
    .sortedWith { first, second -> NaturalPageOrder.compare(first.name.orEmpty(), second.name.orEmpty()) }

private fun UniFile.shareUri(context: Context): Uri =
    if (uri.scheme == ContentResolver.SCHEME_FILE) File(requireNotNull(uri.path)).getUriCompat(context) else uri

internal suspend fun shareDownloadedChapter(
    context: Context,
    manga: Manga,
    source: Source,
    chapter: Chapter,
    enhanced: Boolean,
) {
    try {
        val uri = withContext(Dispatchers.IO) {
            val file = findChapterFile(context, manga, source, chapter, enhanced) ?: return@withContext null
            if (file.isFile) {
                file.shareUri(context)
            } else {
                val output = freshExportFile(context, chapter.name, "cbz")
                try {
                    writeNativeCbz(file, output.outputStream().buffered()) { ensureActive() }
                    output.getUriCompat(context)
                } catch (e: Exception) {
                    output.delete()
                    throw e
                }
            }
        }
        if (uri == null) {
            context.toast(context.stringResource(MR.strings.reader_export_files_missing))
        } else {
            context.startActivity(uri.toShareIntent(context, CBZ_MIME))
        }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        context.logcat(LogPriority.ERROR, e)
        context.toast(context.stringResource(MR.strings.reader_export_failed))
    }
}

internal suspend fun saveDownloadedChapter(
    context: Context,
    manga: Manga,
    source: Source,
    chapter: Chapter,
    enhanced: Boolean,
    destination: Uri,
) = withContext(Dispatchers.IO) {
    try {
        val file = checkNotNull(findChapterFile(context, manga, source, chapter, enhanced))
        val output = checkNotNull(context.contentResolver.openOutputStream(destination, "w"))
        writeNativeCbz(file, output.buffered()) { ensureActive() }
    } catch (e: Exception) {
        runCatching { DocumentsContract.deleteDocument(context.contentResolver, destination) }
        throw e
    }
}

internal suspend fun savePreparedExport(
    context: Context,
    file: File,
    destination: Uri,
    destinationIsNew: Boolean = false,
    onProgress: (ExportSaveProgress) -> Unit,
) {
    val caller = currentCoroutineContext()
    val resolver = context.contentResolver
    // Run cleanup even if the screen is closed before the copy starts.
    withContext(NonCancellable) {
        withContext(Dispatchers.IO) {
            saveVerifiedExport(
                source = file,
                openDestination = { checkNotNull(resolver.openInputStream(destination)) },
                writeDestination = { checkNotNull(resolver.openOutputStream(destination, "w")) },
                removeDestination = { DocumentsContract.deleteDocument(resolver, destination) },
                checkActive = caller::ensureActive,
                onProgress = onProgress,
                destinationIsNew = destinationIsNew,
            )
        }
    }
}

internal suspend fun exportSeriesByChapter(
    context: Context,
    book: ExportBook,
    profileId: String?,
    format: ExportFormat,
    options: MangaConversionOptions,
    mode: EpubImageMode,
    epubImageFormat: ArchiveImageType?,
    destination: Uri,
    onFolder: (String) -> Unit,
    onVerifiedChapter: (Int, Boolean) -> Unit,
) = withContext(Dispatchers.IO) {
    check(book.chapters.isNotEmpty())
    val parent = DocumentsContract.buildDocumentUriUsingTree(
        destination,
        DocumentsContract.getTreeDocumentId(destination),
    )
    val resolver = context.contentResolver
    var seriesFolder: Uri? = null
    book.chapters.forEachIndexed { index, chapter ->
        ensureActive()
        val chapterBook = book.copy(
            metadata = book.metadata.copy(title = "${book.metadata.title} — ${chapter.title}"),
            chapters = listOf(chapter),
            missing = emptyList(),
        )
        val prepared = createEreaderExport(
            context,
            chapterBook,
            profileId,
            format,
            options,
            mode,
            epubImageFormat,
        ) { _, _ -> }
        try {
            ensureActive()
            val folder = seriesFolder ?: run {
                val name = safeExportTitle(book.metadata.title).take(75)
                val created = checkNotNull(
                    DocumentsContract.createDocument(resolver, parent, DocumentsContract.Document.MIME_TYPE_DIR, name),
                )
                seriesFolder = created
                onFolder(runCatching { displayName(context, created) }.getOrDefault(name))
                created
            }
            val digits = maxOf(2, book.chapters.size.toString().length)
            val number = (index + 1).toString().padStart(digits, '0')
            val name = "$number - ${safeExportTitle(chapter.title).take(75)}.${format.extension}"
            val target = checkNotNull(DocumentsContract.createDocument(resolver, folder, format.mime, name))
            savePreparedExport(context, prepared.file, target, destinationIsNew = true) {}
            onVerifiedChapter(index + 1, prepared.skippedMarginCrop)
        } finally {
            prepared.file.parentFile?.deleteRecursively()
        }
    }
}

internal suspend fun saveDownloadedSeries(
    context: Context,
    book: ExportBook,
    edition: ChapterExportSource,
    chapterIds: List<Long>,
    destination: Uri,
    onChapter: (Int, Int) -> Unit,
) = withContext(Dispatchers.IO) {
    val manga = checkNotNull(book.manga)
    val graph = context.appGraph
    val source = graph.sourceManager.getOrStub(manga.source)
    val selected = chapterIds.toHashSet()
    val inputs = graph.getChaptersByMangaId.await(manga.id)
        .filter { selected.isEmpty() || it.id in selected }
        .sortedByDescending { it.sourceOrder }
        .mapNotNull { chapter ->
            ensureActive()
            val file = findChapterFile(context, manga, source, chapter, edition == ChapterExportSource.AI)
            val available = file?.let { if (it.isFile) it.length() != 0L else it.chapterPages().isNotEmpty() } == true
            if (available) chapter to checkNotNull(file) else null
        }
    check(inputs.isNotEmpty() && inputs.size == book.chapters.size)

    val parent = checkNotNull(UniFile.fromUri(context, destination))
    val base = safeExportTitle(manga.title)
    val folderName = generateSequence(1) { it + 1 }
        .map { if (it == 1) base else "$base ($it)" }
        .first { parent.findFile(it) == null }
    val folder = checkNotNull(parent.createDirectory(folderName))
    check(folder.name == folderName)
    val digits = maxOf(2, inputs.size.toString().length)
    inputs.forEachIndexed { index, (chapter, file) ->
        ensureActive()
        val prefix = (index + 1).toString().padStart(digits, '0')
        val output = checkNotNull(folder.createFile("$prefix - ${safeExportTitle(chapter.name)}.cbz"))
        try {
            writeNativeCbz(file, output.openOutputStream().buffered()) { ensureActive() }
        } catch (e: Exception) {
            output.delete()
            throw e
        }
        onChapter(index + 1, inputs.size)
    }
}

private fun writeNativeCbz(file: UniFile, destination: OutputStream, checkActive: () -> Unit) {
    destination.use { output ->
        if (file.isFile) {
            file.openInputStream().use { it.copyToChecked(output, checkActive) }
            return
        }
        val pages = file.chapterPages()
        check(pages.isNotEmpty())
        val comicInfo = file.findFile("ComicInfo.xml")?.takeIf { it.isFile }
        ZipOutputStream(output).use { zip ->
            zip.setLevel(0)
            (pages + listOfNotNull(comicInfo)).forEachIndexed { index, item ->
                checkActive()
                val name = if (item === comicInfo) {
                    "ComicInfo.xml"
                } else {
                    index.toString().padStart(6, '0') + "." + item.name.orEmpty().substringAfterLast('.')
                }
                zip.putNextEntry(ZipEntry(name))
                item.openInputStream().use { it.copyToChecked(zip, checkActive) }
                zip.closeEntry()
            }
        }
    }
}

internal suspend fun loadExportBook(
    context: Context,
    mangaId: Long,
    chapterIds: List<Long>,
    edition: ChapterExportSource,
): ExportBook = withContext(Dispatchers.IO) {
    val graph = context.appGraph
    val manga = checkNotNull(graph.getManga.await(mangaId))
    val source = graph.sourceManager.getOrStub(manga.source)
    val selected = chapterIds.toHashSet()
    val chapters = graph.getChaptersByMangaId.await(mangaId)
        .filter { selected.isEmpty() || it.id in selected }
        .sortedWith(compareBy<Chapter> { it.sourceOrder }.reversed())
    val missing = mutableListOf<Chapter>()
    val enhanced = edition == ChapterExportSource.AI
    val inputs = chapters.mapNotNull { chapter ->
        ensureActive()
        val file = findChapterFile(context, manga, source, chapter, enhanced)
        val files = when {
            file == null -> emptyList()
            file.isFile -> if (file.length() != 0L) listOf(file.uri) else emptyList()
            else -> file.chapterPages().map { it.uri }
        }
        if (files.isEmpty()) {
            missing += chapter
            null
        } else {
            ExportChapter(chapter.name, files, enhanced)
        }
    }
    ExportBook(
        metadata = ExtendedMetadata(
            title = manga.title,
            author = manga.author.orEmpty(),
            artist = manga.artist.orEmpty(),
            description = manga.description.orEmpty(),
            genres = manga.genre.orEmpty(),
        ),
        chapters = inputs,
        missing = missing,
        manga = manga,
    )
}

private fun displayName(context: Context, uri: Uri): String = context.contentResolver
    .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
    ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
    ?: uri.lastPathSegment.orEmpty()

internal suspend fun loadImportedExport(context: Context, uris: List<Uri>): ExportBook = withContext(Dispatchers.IO) {
    val chapters = uris.distinct().map { uri ->
        ensureActive()
        val name = displayName(context, uri)
        val extension = name.substringAfterLast('.').lowercase()
        require(extension in setOf("cbz", "zip") || isEreaderPageImage(name))
        val stem = name.substringBeforeLast('.')
        val metadata = if (extension == "cbz" || extension == "zip") inspectComicArchive(context, uri) else null
        val chapter = metadata?.chapter?.ifBlank { stem } ?: stem
        ExportChapter(chapter, listOf(uri), metadata?.enhanced == true) to metadata
    }.sortedWith { first, second -> NaturalPageOrder.compare(first.first.title, second.first.title) }
    val comicInfo = chapters.mapNotNull { it.second }.firstOrNull()
    val title = comicInfo?.series?.takeIf { it.isNotBlank() } ?: if (chapters.size == 1) {
        chapters.single().first.title
    } else {
        context.stringResource(MR.strings.reader_export_import)
    }
    ExportBook(
        ExtendedMetadata(title, author = comicInfo?.writer.orEmpty(), description = comicInfo?.summary.orEmpty()),
        chapters.map { it.first },
    )
}

private data class ImportedComicInfo(
    val enhanced: Boolean,
    val series: String,
    val chapter: String,
    val writer: String,
    val summary: String,
)

private suspend fun inspectComicArchive(context: Context, uri: Uri): ImportedComicInfo = withContext(Dispatchers.IO) {
    val temp = File.createTempFile("scan-comic-", ".zip", context.cacheDir)
    try {
        checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            temp.outputStream().use { input.copyToChecked(it, { ensureActive() }, 2L * 1024 * 1024 * 1024) }
        }
        ZipFile(temp).use { zip ->
            val enhanced = zip.getEntry(AiCbz.SETTINGS_ENTRY)?.let { !it.isDirectory && it.size in 1L..65_536L } == true
            val info = zip.getEntry("ComicInfo.xml")?.takeIf { !it.isDirectory && it.size in 1L..262_144L }
            val fields = mutableMapOf<String, String>()
            if (info != null) {
                val bytes = ByteArrayOutputStream().use { output ->
                    zip.getInputStream(info).use { it.copyToChecked(output, { ensureActive() }, 262_144) }
                    output.toByteArray()
                }
                val parser = Xml.newPullParser()
                runCatching {
                    parser.setFeature(org.xmlpull.v1.XmlPullParser.FEATURE_PROCESS_DOCDECL, false)
                    parser.setInput(bytes.inputStream(), null)
                    while (parser.next() != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
                        if (parser.eventType == org.xmlpull.v1.XmlPullParser.START_TAG &&
                            parser.depth == 2 && parser.name in setOf("Series", "Title", "Writer", "Summary")
                        ) {
                            val key = parser.name
                            fields[key] = parser.nextText().take(4096)
                        }
                    }
                }
            }
            ImportedComicInfo(
                enhanced,
                fields["Series"].orEmpty(),
                fields["Title"].orEmpty(),
                fields["Writer"].orEmpty(),
                fields["Summary"].orEmpty(),
            )
        }
    } finally {
        temp.delete()
    }
}

internal suspend fun previewEreaderExport(
    context: Context,
    book: ExportBook,
    profileId: String?,
    format: ExportFormat,
    options: MangaConversionOptions,
    epubImageMode: EpubImageMode,
    epubImageFormat: ArchiveImageType?,
): EreaderExportPreview = withContext(Dispatchers.IO) {
    val temporary = freshExportFile(context, "preview", "png").parentFile!!
    try {
        val fixed = format == ExportFormat.XTC || format == ExportFormat.XTCH
        val depth = if (format == ExportFormat.XTC) 1 else 2
        val reader = AndroidPageSource(context, temporary) { ensureActive() }
        val chapter = book.chapters.first()
        val uri = chapter.files.first()
        if (epubImageMode == EpubImageMode.PRESERVE) {
            require(format.isEpub())
            var skippedMarginCrop = false
            val bitmap = reader.previewPreservedPage(uri, options.cropWhiteMargins, epubImageFormat) {
                skippedMarginCrop = true
            }
            return@withContext EreaderExportPreview(bitmap, skippedMarginCrop)
        }
        val profile = NooirDeviceProfiles.forId(requireNotNull(profileId))
        val page = reader.previewFirstPage(
            uri,
            profile.width,
            profile.height,
            depth,
            options.copy(
                archiveGrayscale = !fixed && !options.epubColor,
                sharpeningLevel = if (format.isEpub()) options.sharpeningLevel else SharpeningLevel.OFF,
            ),
            fixed,
            maxFrames = 1,
            qualityDownscale = format.isEpub() && chapter.isAi,
            archiveImageType = epubImageFormat.takeIf { format.isEpub() } ?: ArchiveImageType.PNG,
        ).first()
        val bytes = page.archiveImage?.bytes ?: GrayscalePng.encode(page)
        EreaderExportPreview(checkNotNull(android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size)))
    } finally {
        temporary.deleteRecursively()
    }
}

private fun freshExportFile(context: Context, title: String, extension: String): File {
    val root = File(context.cacheDir, "reader-exports").apply { mkdirs() }
    val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
    root.listFiles()?.filter { it.isDirectory && it.lastModified() < cutoff }?.forEach(File::deleteRecursively)
    val directory = kotlin.io.path.createTempDirectory(root.toPath(), "book-").toFile()
    return File(directory, "${safeExportTitle(title)}.$extension")
}

internal fun safeExportTitle(title: String): String = title.map { char ->
    if (char.isISOControl() || char in "/\\:*?<>|") '_' else char
}.joinToString("").trim(' ', '.').take(100).ifBlank { "export" }

internal suspend fun createEreaderExport(
    context: Context,
    book: ExportBook,
    profileId: String?,
    choice: ExportFormat,
    options: MangaConversionOptions,
    epubImageMode: EpubImageMode,
    epubImageFormat: ArchiveImageType?,
    onChapter: (Int, Int) -> Unit,
): EreaderExportResult = withContext(Dispatchers.IO) {
    val preserve = epubImageMode == EpubImageMode.PRESERVE
    val profile = if (preserve) null else NooirDeviceProfiles.forId(requireNotNull(profileId))
    val format = if (preserve) {
        require(choice.isEpub())
        choice
    } else {
        choice.resolved(requireNotNull(profile).id)
    }
    val output = freshExportFile(context, book.metadata.title, format.extension)
    val workspace = checkNotNull(output.parentFile)
    val reader = AndroidPageSource(context, workspace) { ensureActive() }
    val xtc = format == ExportFormat.XTC || format == ExportFormat.XTCH
    val renderOptions = if (format.isEpub()) options else options.copy(sharpeningLevel = SharpeningLevel.OFF)
    val depth = if (format == ExportFormat.XTC) 1 else 2
    val direction = if (options.rightToLeft) ReadingDirection.RIGHT_TO_LEFT else ReadingDirection.LEFT_TO_RIGHT
    val metadata = book.metadata.copy(
        direction = direction,
        epubLandscape = preserve && options.orientation == "LANDSCAPE",
    )
    val chapterEntries = mutableListOf<BookChapter>()
    var pageCount = 0
    var skippedMarginCrop = false
    try {
        output.outputStream().buffered().use { stream ->
            if (xtc) {
                val target = requireNotNull(profile)
                val pages = sequence {
                    book.chapters.forEachIndexed { index, chapter ->
                        ensureActive()
                        onChapter(index + 1, book.chapters.size)
                        val first = pageCount
                        for (page in reader.pages(
                            chapter.files,
                            target.width,
                            target.height,
                            depth,
                            renderOptions,
                            true,
                        )) {
                            pageCount++
                            yield(page)
                        }
                        if (pageCount > first) chapterEntries += BookChapter(chapter.title, first, pageCount - 1)
                    }
                }
                XtcCodec.write(
                    if (depth == 1) XtcFormat.XTC else XtcFormat.XTCH,
                    pages,
                    stream,
                    workspace,
                    metadata.xtc(),
                    chapterResolver = { chapterEntries.toList() },
                    direction = direction,
                    checkOutputCancelled = { ensureActive() },
                )
            } else {
                val pages = sequence {
                    book.chapters.forEachIndexed { index, chapter ->
                        ensureActive()
                        onChapter(index + 1, book.chapters.size)
                        if (preserve) {
                            for (page in reader.preservedPages(
                                chapter.files,
                                chapter.title,
                                options.cropWhiteMargins,
                                epubImageFormat,
                                onMarginCropSkipped = { skippedMarginCrop = true },
                            )) {
                                pageCount++
                                yield(page)
                            }
                            return@forEachIndexed
                        }
                        val target = requireNotNull(profile)
                        for (page in reader.pages(
                            chapter.files,
                            target.width,
                            target.height,
                            depth,
                            renderOptions.copy(archiveGrayscale = !options.epubColor),
                            false,
                            qualityDownscale = format.isEpub() && chapter.isAi,
                            archiveImageType = epubImageFormat.takeIf { format.isEpub() } ?: ArchiveImageType.PNG,
                        )) {
                            pageCount++
                            yield(
                                ArchivePage(
                                    chapter.title,
                                    page.archiveImage?.bytes ?: GrayscalePng.encode(page),
                                    page.width,
                                    page.height,
                                    imageType = page.archiveImage?.type ?: ArchiveImageType.PNG,
                                ),
                            )
                        }
                    }
                }
                BookArchiveWriter.write(format, pages, stream, metadata)
            }
        }
        check(pageCount > 0 && output.length() > 0L)
        if (!xtc) {
            ZipFile(output).use { zip ->
                check(
                    zip.entries().asSequence().any {
                        !it.isDirectory && (it.name.endsWith(".png") || it.name.endsWith(".jpg"))
                    },
                )
            }
        }
        EreaderExportResult(output, skippedMarginCrop)
    } catch (e: Exception) {
        workspace.deleteRecursively()
        throw e
    }
}
