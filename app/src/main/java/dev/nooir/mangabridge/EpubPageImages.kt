package dev.nooir.mangabridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BitmapRegionDecoder
import android.graphics.Rect
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.AreaDownsampler
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import kotlin.math.ceil

private val ereaderPageExtensions = setOf("png", "jpg", "jpeg", "webp", "bmp", "gif", "avif", "heif", "heic")

internal fun isEreaderPageImage(name: String): Boolean =
    name.substringAfterLast('.', "").lowercase() in ereaderPageExtensions

internal fun preservedEpubPage(chapter: String, open: () -> InputStream, checkActive: () -> Unit): ArchivePage {
    val (width, height, mime) = checkNotNull(MangaImageDecoding.readInfo(open)) { "Unsupported manga image" }
    val type = when (mime) {
        "image/jpeg" -> ArchiveImageType.JPEG
        "image/png" -> ArchiveImageType.PNG
        else -> null
    }
    val bytes = ByteArrayOutputStream().use { buffer ->
        if (type != null) {
            open().use { input ->
                input.copyToChecked(buffer, checkActive, 128L * 1024 * 1024)
            }
        } else {
            // EPUB 2/3 and Kindle can share PNG when the input uses another image format.
            require(width.toLong() * height <= minOf(24_000_000L, Runtime.getRuntime().maxMemory() / 12)) {
                "Image too large for lossless conversion to PNG"
            }
            val bitmap = checkNotNull(MangaImageDecoding.decode(open)) { "Image decoding failed" }
            try {
                checkActive()
                check(bitmap.width == width && bitmap.height == height)
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, buffer))
            } finally {
                bitmap.recycle()
            }
        }
        buffer.toByteArray()
    }
    return ArchivePage(chapter, bytes, width, height, imageType = type ?: ArchiveImageType.PNG)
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
