package dev.nooir.mangabridge

import android.content.Context
import android.net.Uri
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.BookChapter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.GrayscalePng
import dev.nooir.bridge.NooirDeviceProfile
import dev.nooir.bridge.ReadingDirection
import dev.nooir.bridge.SharpeningLevel
import dev.nooir.bridge.XtcCodec
import dev.nooir.bridge.XtcFormat
import java.io.File
import java.util.zip.ZipFile

internal data class ArchiveChapter(val title: String, val files: List<Uri>, val isAi: Boolean)

internal fun writeEreaderArchive(
    context: Context,
    metadataSource: ExtendedMetadata,
    chapters: List<ArchiveChapter>,
    profile: NooirDeviceProfile?,
    format: ExportFormat,
    options: MangaConversionOptions,
    preserve: Boolean,
    epubImageFormat: ArchiveImageType?,
    output: File,
    checkActive: () -> Unit,
    onChapter: (Int, Int) -> Unit,
): Boolean {
    val workspace = checkNotNull(output.parentFile)
    val reader = AndroidPageSource(context, workspace, checkActive)
    val xtc = format == ExportFormat.XTC || format == ExportFormat.XTCH
    val renderOptions = if ((format == ExportFormat.EPUB || format == ExportFormat.EPUB2)) options else options.copy(sharpeningLevel = SharpeningLevel.OFF)
    val depth = if (format == ExportFormat.XTC) 1 else 2
    val direction = if (options.rightToLeft) ReadingDirection.RIGHT_TO_LEFT else ReadingDirection.LEFT_TO_RIGHT
    val metadata = metadataSource.copy(
        direction = direction,
        epubLandscape = preserve && options.orientation == "LANDSCAPE",
    )
    val chapterEntries = mutableListOf<BookChapter>()
    var pageCount = 0
    var skippedMarginCrop = false
    output.outputStream().buffered().use { stream ->
        if (xtc) {
            val target = requireNotNull(profile)
            val pages = sequence {
                chapters.forEachIndexed { index, chapter ->
                    checkActive()
                    onChapter(index + 1, chapters.size)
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
                checkOutputCancelled = { checkActive() },
            )
        } else {
            val pages = sequence {
                chapters.forEachIndexed { index, chapter ->
                    checkActive()
                    onChapter(index + 1, chapters.size)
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
                        qualityDownscale = (format == ExportFormat.EPUB || format == ExportFormat.EPUB2) && chapter.isAi,
                        archiveImageType = epubImageFormat.takeIf { (format == ExportFormat.EPUB || format == ExportFormat.EPUB2) } ?: ArchiveImageType.PNG,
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
    return skippedMarginCrop
}
