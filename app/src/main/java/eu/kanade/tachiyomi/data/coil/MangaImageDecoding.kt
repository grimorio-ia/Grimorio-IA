package eu.kanade.tachiyomi.data.coil

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import tachiyomi.core.common.util.system.ImageUtil
import tachiyomi.decoder.ImageDecoder
import java.io.InputStream

/** Decode saved pages with the same format coverage as the reader. */
internal object MangaImageDecoding {
    data class Info(val width: Int, val height: Int, val mime: String)

    fun readInfo(open: () -> InputStream): Info? {
        val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        open().use { BitmapFactory.decodeStream(it, null, options) }
        val mime = options.outMimeType
        if (options.outWidth > 0 && options.outHeight > 0 && mime != null) {
            return Info(options.outWidth, options.outHeight, mime)
        }
        val type = ImageUtil.findImageType(open) ?: return null
        return withReaderDecoder(open) { decoder ->
            if (decoder.width > 0 && decoder.height > 0) Info(decoder.width, decoder.height, type.mime) else null
        }
    }

    fun decode(open: () -> InputStream, sampleSize: Int = 1): Bitmap? {
        val options = BitmapFactory.Options().apply { inSampleSize = sampleSize }
        return open().use { BitmapFactory.decodeStream(it, null, options) }
            ?: withReaderDecoder(open) { it.decode(sampleSize = sampleSize) }
    }

    private fun <T> withReaderDecoder(open: () -> InputStream, use: (ImageDecoder) -> T?): T? {
        return open().use { stream ->
            val decoder = try {
                ImageDecoder.newInstance(stream, false, null)
            } catch (_: Exception) {
                return@use null
            } ?: return@use null
            try {
                use(decoder)
            } catch (_: Exception) {
                null
            } finally {
                decoder.recycle()
            }
        }
    }
}
