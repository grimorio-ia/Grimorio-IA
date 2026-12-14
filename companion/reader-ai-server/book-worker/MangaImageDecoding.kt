package eu.kanade.tachiyomi.data.coil

import dev.nooir.desktop.graphics.Bitmap
import dev.nooir.desktop.graphics.BitmapRegionDecoder
import java.io.InputStream

internal object MangaImageDecoding {
    data class ImageInfo(val width: Int, val height: Int, val mime: String)

    fun readInfo(open: () -> InputStream): ImageInfo? = open().use { stream ->
        val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: return@use null
        try {
            val (width, height, mime) = decoder.info()
            ImageInfo(width, height, mime)
        } finally { decoder.recycle() }
    }
    fun decode(open: () -> InputStream, sample: Int = 1): Bitmap? = open().use { stream ->
        val decoder = BitmapRegionDecoder.newInstance(stream, false) ?: return@use null
        try {
            require(decoder.width.toLong() * decoder.height <= 160_000_000L) { "Source image is too large" }
            decoder.decode(sample)
        } finally { decoder.recycle() }
    }
}
