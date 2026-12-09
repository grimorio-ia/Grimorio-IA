package dev.nooir.mangabridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.AreaDownsampler
import dev.nooir.bridge.PageRegion
import dev.nooir.bridge.PanelWhitespaceCrop
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import kotlin.math.ceil

private const val MAX_EPUB_IMAGE_BYTES = 128L * 1024 * 1024
private const val MAX_FULL_SIZE_EPUB_PIXELS = 48_000_000L
private const val EPUB_JPEG_QUALITY = 95

private val ereaderPageExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif", "avif", "heif", "heic")

internal fun isEreaderPageImage(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in ereaderPageExtensions

internal fun preservedEpubPage(
    chapter: String,
    open: () -> InputStream,
    cropWhiteMargins: Boolean,
    workspace: File,
    checkActive: () -> Unit,
    imageFormat: ArchiveImageType? = null,
    onMarginCropSkipped: () -> Unit = {},
): ArchivePage {
    val (width, height, mime) = checkNotNull(MangaImageDecoding.readInfo(open)) { "Unsupported manga image" }
    val type = when (mime) {
        "image/jpeg" -> ArchiveImageType.JPEG
        "image/png" -> ArchiveImageType.PNG
        else -> null
    }
    val needsConversion = type == null || (imageFormat != null && type != imageFormat)
    val outputType = imageFormat ?: ArchiveImageType.PNG
    if (cropWhiteMargins || needsConversion) {
        val runtime = Runtime.getRuntime()
        val availableHeap = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        // The decoded source and cropped copy can both be live during encoding.
        val pixelBudget = minOf(MAX_FULL_SIZE_EPUB_PIXELS, availableHeap / 12)
        if (width.toLong() * height <= pixelBudget) {
            val temporary = File.createTempFile("nooir-epub-page-", ".tmp", workspace)
            try {
                val full = PageRegion(0, 0, width, height)
                val region = writePreservedImage(
                    open,
                    full,
                    needsConversion,
                    cropWhiteMargins,
                    temporary,
                    outputType,
                    checkActive,
                )
                if (region != null) {
                    checkActive()
                    require(temporary.length() in 1L..MAX_EPUB_IMAGE_BYTES) { "EPUB image exceeds the size limit" }
                    return ArchivePage(
                        chapter,
                        temporary.readBytes(),
                        region.width,
                        region.height,
                        imageType = outputType,
                    )
                }
            } finally {
                temporary.delete()
            }
        } else {
            require(!needsConversion) { "Image too large to convert safely at its original resolution" }
            onMarginCropSkipped()
        }
    }
    val bytes = ByteArrayOutputStream().use { buffer ->
        open().use { input -> input.copyToChecked(buffer, checkActive, MAX_EPUB_IMAGE_BYTES) }
        buffer.toByteArray()
    }
    return ArchivePage(chapter, bytes, width, height, imageType = checkNotNull(type))
}

private fun writePreservedImage(
    open: () -> InputStream,
    full: PageRegion,
    needsConversion: Boolean,
    cropWhiteMargins: Boolean,
    destination: File,
    type: ArchiveImageType,
    checkActive: () -> Unit,
): PageRegion? {
    checkActive()
    val bitmap = checkNotNull(MangaImageDecoding.decode(open)) { "Image decoding failed" }
    try {
        check(bitmap.width == full.width && bitmap.height == full.height)
        val region = if (cropWhiteMargins) trimVerifiedWhitespace(bitmap, full, checkActive) else full
        if (!needsConversion && region == full) return null
        val image = if (region == full) {
            bitmap
        } else {
            Bitmap.createBitmap(bitmap, region.left, region.top, region.width, region.height)
        }
        try {
            checkActive()
            destination.outputStream().buffered().use { image.writeArchiveImage(type, it) }
        } finally {
            if (image !== bitmap) image.recycle()
        }
        return region
    } finally {
        bitmap.recycle()
    }
}

internal fun Bitmap.writeArchiveImage(type: ArchiveImageType, output: OutputStream) {
    if (type == ArchiveImageType.PNG) {
        check(compress(Bitmap.CompressFormat.PNG, 100, output)) { "PNG export failed" }
        return
    }
    if (!hasAlpha()) {
        check(compress(Bitmap.CompressFormat.JPEG, EPUB_JPEG_QUALITY, output)) { "JPG export failed" }
        return
    }

    val opaque = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
    try {
        opaque.setHasAlpha(false)
        val canvas = Canvas(opaque)
        canvas.drawColor(Color.WHITE)
        canvas.drawBitmap(this, null, Rect(0, 0, width, height), null)
        check(opaque.compress(Bitmap.CompressFormat.JPEG, EPUB_JPEG_QUALITY, output)) { "JPG export failed" }
    } finally {
        opaque.recycle()
    }
}

internal fun trimVerifiedWhitespace(bitmap: Bitmap, region: PageRegion, checkActive: () -> Unit): PageRegion {
    val row = IntArray(region.width)
    var loadedY = -1
    return PanelWhitespaceCrop.trim(region) { x, y ->
        if (loadedY != y) {
            checkActive()
            bitmap.getPixels(row, 0, region.width, region.left, y, region.width, 1)
            loadedY = y
        }
        val color = row[x - region.left]
        val alpha = Color.alpha(color)
        val luminance = (Color.red(color) * 299 + Color.green(color) * 587 + Color.blue(color) * 114) / 1000
        (luminance * alpha + 255 * (255 - alpha)) / 255 < 249
    }
}

/** Reads the original image in strips so ZIP pages do not need a second full-size bitmap. */
internal fun resizeEpubRegion(
    open: () -> InputStream,
    sampled: Bitmap,
    crop: Rect,
    width: Int,
    height: Int,
    checkActive: () -> Unit,
): Bitmap? {
    return open().use { stream ->
        @Suppress("DEPRECATION")
        val decoder = try {
            BitmapRegionDecoder.newInstance(stream, false)
        } catch (_: IOException) {
            null
        } ?: return@use null
        var strip: Bitmap? = null
        try {
            val xScale = decoder.width.toDouble() / sampled.width
            val yScale = decoder.height.toDouble() / sampled.height
            val left = (crop.left * xScale).toInt()
            val top = (crop.top * yScale).toInt()
            val right = ceil(crop.right * xScale).toInt().coerceAtMost(decoder.width)
            val bottom = ceil(crop.bottom * yScale).toInt().coerceAtMost(decoder.height)
            val sourceWidth = right - left
            val sourceHeight = bottom - top
            if (width > sourceWidth || height > sourceHeight) return@use null
            val rows = (1_000_000 / sourceWidth).coerceIn(1, 128)
            var stripStart = -1
            val decodeOptions = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
            val pixels = AreaDownsampler.resize(sourceWidth, sourceHeight, width, height) { row, destination ->
                checkActive()
                if (strip == null || row >= stripStart + checkNotNull(strip).height) {
                    strip?.recycle()
                    stripStart = row
                    strip = decoder.decodeRegion(
                        Rect(left, top + row, right, minOf(bottom, top + row + rows)),
                        decodeOptions,
                    ) ?: throw IOException("Could not decode an image region")
                }
                checkNotNull(strip).getPixels(destination, 0, sourceWidth, 0, row - stripStart, sourceWidth, 1)
            }
            Bitmap.createBitmap(pixels, width, height, Bitmap.Config.ARGB_8888)
        } catch (_: IOException) {
            null
        } finally {
            strip?.recycle()
            decoder.recycle()
        }
    }
}
