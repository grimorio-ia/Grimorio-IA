package eu.kanade.tachiyomi.data.transfer

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import mihon.app.di.appGraph
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import kotlin.math.roundToInt

private const val THUMBNAIL_EDGE = 160

internal fun thumbnailForTransfer(context: Context, manga: Manga): String? {
    val cache = context.appGraph.coverCache
    val file = cache.getCustomCoverFile(manga.id).takeIf { it.isFile }
        ?: cache.getCoverFile(manga.thumbnailUrl)?.takeIf { it.isFile }
        ?: return null
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFile(file.path, options)
    val longEdge = maxOf(options.outWidth, options.outHeight)
    if (options.outWidth < 1 || options.outHeight < 1) return null

    options.inJustDecodeBounds = false
    options.inSampleSize = 1
    while (longEdge / options.inSampleSize > THUMBNAIL_EDGE * 2) options.inSampleSize *= 2
    val source = BitmapFactory.decodeFile(file.path, options) ?: return null
    try {
        val scale = THUMBNAIL_EDGE.toFloat() / maxOf(source.width, source.height)
        val thumbnail = if (scale < 1) {
            Bitmap.createScaledBitmap(
                source,
                (source.width * scale).roundToInt().coerceAtLeast(1),
                (source.height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
        } else {
            source
        }
        try {
            val buffer = ByteArrayOutputStream()
            for (quality in listOf(72, 55, 38)) {
                buffer.reset()
                if (!thumbnail.compress(Bitmap.CompressFormat.JPEG, quality, buffer)) return null
                val encoded = Base64.encodeToString(buffer.toByteArray(), Base64.NO_WRAP)
                if (encoded.length <= MAX_TRANSFER_COVER_CHARS) return encoded
            }
            return null
        } finally {
            if (thumbnail !== source) thumbnail.recycle()
        }
    } finally {
        source.recycle()
    }
}

internal fun decodeTransferThumbnail(encoded: String): Bitmap? {
    if (encoded.length !in 1..MAX_TRANSFER_COVER_CHARS) return null
    val bytes = try {
        Base64.decode(encoded, Base64.NO_WRAP)
    } catch (_: IllegalArgumentException) {
        return null
    }
    val options = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options)
    if (options.outMimeType != "image/jpeg" ||
        options.outWidth !in 1..THUMBNAIL_EDGE || options.outHeight !in 1..THUMBNAIL_EDGE
    ) {
        return null
    }
    return BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
}
