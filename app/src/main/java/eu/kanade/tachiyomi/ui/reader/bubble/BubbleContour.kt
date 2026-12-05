package eu.kanade.tachiyomi.ui.reader.bubble

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import kotlinx.serialization.Serializable
import java.io.ByteArrayOutputStream
import java.util.Base64
import kotlin.math.ceil
import kotlin.math.floor

@Serializable
internal data class PreparedBubbleContour(val text: BubbleBox, val window: BubbleBox, val mask: String) {
    fun render(page: Bitmap): BubbleCutout? {
        if (mask.length > MAX_CONTOUR_BYTES) return null
        val bytes = try {
            Base64.getDecoder().decode(mask)
        } catch (_: IllegalArgumentException) {
            return null
        }
        val info = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, info)
        if (info.outWidth != CONTOUR_SIZE || info.outHeight != CONTOUR_SIZE) return null
        val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size) ?: return null
        return try {
            renderContour(page, window, bitmap)
        } finally {
            bitmap.recycle()
        }
    }
}

internal const val CONTOUR_SIZE = 192
internal const val MAX_CONTOUR_BYTES = 32 * 1024

internal fun needsBubbleContour(page: Bitmap, text: BubbleBox): Boolean =
    !hasCutoutOutline(page, text)

internal fun contourSearch(text: BubbleBox) = BubbleBox(
    (text.left - text.width * 1.05f).coerceAtLeast(0f),
    (text.top - text.height * 1.25f).coerceAtLeast(0f),
    (text.right + text.width * 1.05f).coerceAtMost(1f),
    (text.bottom + text.height * 1.25f).coerceAtMost(1f),
)

internal fun encodeContour(mask: Bitmap): String {
    val out = ByteArrayOutputStream()
    check(mask.compress(Bitmap.CompressFormat.PNG, 100, out))
    return Base64.getEncoder().encodeToString(out.toByteArray())
}

private fun renderContour(page: Bitmap, window: BubbleBox, mask: Bitmap): BubbleCutout? {
    if (BubbleBox.read(window.left, window.top, window.right, window.bottom) != window) return null
    val pixels = IntArray(CONTOUR_SIZE * CONTOUR_SIZE)
    mask.getPixels(pixels, 0, CONTOUR_SIZE, 0, 0, CONTOUR_SIZE, CONTOUR_SIZE)
    var left = CONTOUR_SIZE
    var top = CONTOUR_SIZE
    var right = 0
    var bottom = 0
    var filled = 0
    pixels.forEachIndexed { index, color ->
        if ((color and 255) > 127) {
            val x = index % CONTOUR_SIZE
            val y = index / CONTOUR_SIZE
            left = minOf(left, x)
            top = minOf(top, y)
            right = maxOf(right, x + 1)
            bottom = maxOf(bottom, y + 1)
            filled++
        }
    }
    if (filled !in pixels.size / 25..pixels.size * 82 / 100) return null
    if ((left == 0 && window.left > 0f) || (right == CONTOUR_SIZE && window.right < 1f) ||
        (top == 0 && window.top > 0f) || (bottom == CONTOUR_SIZE && window.bottom < 1f)
    ) {
        return null
    }
    val x0 = floor(window.left * page.width).toInt()
    val y0 = floor(window.top * page.height).toInt()
    val w = ceil(window.right * page.width).toInt() - x0
    val h = ceil(window.bottom * page.height).toInt() - y0
    val x1 = x0 + left * w / CONTOUR_SIZE
    val y1 = y0 + top * h / CONTOUR_SIZE
    val x2 = x0 + (right * w + CONTOUR_SIZE - 1) / CONTOUR_SIZE
    val y2 = y0 + (bottom * h + CONTOUR_SIZE - 1) / CONTOUR_SIZE
    val resultWidth = x2 - x1
    val resultHeight = y2 - y1
    if (resultWidth <= 0 || resultHeight <= 0) return null
    val result = IntArray(resultWidth * resultHeight)
    page.getPixels(result, 0, resultWidth, x1, y1, resultWidth, resultHeight)
    for (y in 0 until resultHeight) {
        val row = ((y + y1 - y0) * CONTOUR_SIZE / h) * CONTOUR_SIZE
        for (x in 0 until resultWidth) {
            val column = (x + x1 - x0) * CONTOUR_SIZE / w
            if ((pixels[row + column] and 255) <= 127) result[y * resultWidth + x] = 0
        }
    }
    return BubbleCutout(
        Bitmap.createBitmap(result, resultWidth, resultHeight, Bitmap.Config.ARGB_8888),
        BubbleBox(
            x1.toFloat() / page.width,
            y1.toFloat() / page.height,
            x2.toFloat() / page.width,
            y2.toFloat() / page.height,
        ),
        refinedByAi = true,
    )
}
