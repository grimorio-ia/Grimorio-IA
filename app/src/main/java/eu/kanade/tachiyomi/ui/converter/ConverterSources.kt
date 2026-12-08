package eu.kanade.tachiyomi.ui.converter

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import dev.nooir.mangabridge.isEreaderPageImage
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import eu.kanade.tachiyomi.util.lang.compareToCaseInsensitiveNaturalOrder
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipFile
import kotlin.math.roundToInt

internal const val MAX_CONVERTER_FILE_BYTES = 2L * 1024 * 1024 * 1024
private const val MAX_IMAGE_BYTES = 64L * 1024 * 1024
private const val PDF_MAX_EDGE = 1800f
private const val MAX_PAGES = 65_535

internal enum class ConverterInputType { EPUB, PDF, COMIC, IMAGE }

internal data class ConverterInput(
    val uri: Uri,
    val name: String,
    val type: ConverterInputType?,
)

internal fun ContentResolver.converterInput(uri: Uri): ConverterInput {
    val name = converterDocumentName(uri) ?: uri.lastPathSegment?.substringAfterLast('/') ?: "document"
    val mime = getType(uri)
    val type = when {
        name.endsWith(".epub", true) || mime == "application/epub+zip" -> ConverterInputType.EPUB
        name.endsWith(".pdf", true) || mime == "application/pdf" -> ConverterInputType.PDF
        name.endsWith(".cbz", true) || name.endsWith(".zip", true) ||
            mime in setOf("application/vnd.comicbook+zip", "application/zip") -> ConverterInputType.COMIC
        isEreaderPageImage(name) || mime?.startsWith("image/") == true -> ConverterInputType.IMAGE
        else -> null
    }
    return ConverterInput(uri, name, type)
}

internal fun ContentResolver.converterDocumentName(uri: Uri): String? =
    query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
        if (it.moveToFirst()) it.getString(0) else null
    }

internal fun InputStream.readConverterImage(checkActive: () -> Unit): ByteArray =
    ByteArrayOutputStream().use { result ->
        copyToChecked(result, checkActive, MAX_IMAGE_BYTES)
        result.toByteArray()
    }

internal suspend fun forEachConverterPage(
    source: File,
    type: ConverterInputType,
    checkActive: () -> Unit,
    consume: suspend (ByteArray, Int, Int) -> Unit,
) {
    when (type) {
        ConverterInputType.PDF -> usePdfRenderer(source) { renderer ->
            val total = renderer.pageCount
            require(total in 1..MAX_PAGES)
            repeat(total) { index ->
                checkActive()
                val image = renderer.openPage(index).use(::renderConverterPdfPage)
                consume(image, index + 1, total)
            }
        }
        ConverterInputType.COMIC -> ZipFile(source).use { archive ->
            val pages = archive.entries().asSequence()
                .filter {
                    !it.isDirectory &&
                        it.name.split('/').none { part -> part == "__MACOSX" || part.startsWith('.') } &&
                        isEreaderPageImage(it.name)
                }
                .sortedWith { first, second -> first.name.compareToCaseInsensitiveNaturalOrder(second.name) }
                .toList()
            if (pages.isEmpty()) throw ConversionException(ConversionIssue.NO_IMAGES)
            require(pages.size <= MAX_PAGES)
            pages.forEachIndexed { index, entry ->
                val image = archive.getInputStream(entry).use { it.readConverterImage(checkActive) }
                consume(image, index + 1, pages.size)
            }
        }
        ConverterInputType.IMAGE -> consume(source.inputStream().use { it.readConverterImage(checkActive) }, 1, 1)
        ConverterInputType.EPUB -> error("EPUB images are replaced inside the original archive")
    }
}

private inline fun <T> usePdfRenderer(source: File, read: (PdfRenderer) -> T): T {
    val descriptor = ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
    val renderer = try {
        PdfRenderer(descriptor)
    } catch (e: SecurityException) {
        descriptor.close()
        throw ConversionException(ConversionIssue.PROTECTED)
    } catch (e: Exception) {
        descriptor.close()
        throw e
    }
    return renderer.use(read)
}

private fun renderConverterPdfPage(page: PdfRenderer.Page): ByteArray {
    require(page.width > 0 && page.height > 0)
    val scale = minOf(2f, PDF_MAX_EDGE / maxOf(page.width, page.height))
    val width = (page.width * scale).roundToInt().coerceAtLeast(1)
    val height = (page.height * scale).roundToInt().coerceAtLeast(1)
    val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        bitmap.eraseColor(Color.WHITE)
        val transform = Matrix().apply { setScale(scale, scale) }
        page.render(bitmap, null, transform, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
        return ByteArrayOutputStream().use { result ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, result))
            result.toByteArray()
        }
    } finally {
        bitmap.recycle()
    }
}
