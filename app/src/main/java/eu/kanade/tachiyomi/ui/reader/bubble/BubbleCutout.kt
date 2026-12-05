package eu.kanade.tachiyomi.ui.reader.bubble

import android.graphics.Bitmap
import android.graphics.Rect
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

internal data class BubbleCutout(val bitmap: Bitmap, val bounds: BubbleBox, val refinedByAi: Boolean = false)

internal fun hasBubbleOutline(page: Bitmap, text: BubbleBox): Boolean =
    sampleBubbleMask(page, text, horizontalPadding = 1.3f, verticalPadding = 1.65f) != null

internal fun hasCutoutOutline(page: Bitmap, text: BubbleBox): Boolean =
    sampleBubbleMask(page, text, horizontalPadding = .65f, verticalPadding = .85f) != null

internal fun makeBubbleCutout(page: Bitmap, text: BubbleBox, contour: PreparedBubbleContour? = null): BubbleCutout {
    val sampled = sampleBubbleMask(page, text, horizontalPadding = .65f, verticalPadding = .85f)
    if (sampled == null) {
        contour?.takeIf { it.text == text }?.render(page)?.let { return it }
        val bounds = text.padded()
        val rect = pixelBounds(page, bounds)
        return BubbleCutout(Bitmap.createBitmap(page, rect.left, rect.top, rect.width(), rect.height()), bounds)
    }
    val (mask, search, width, height) = sampled
    val sx = width.toFloat() / search.width()
    val sy = height.toFloat() / search.height()
    val rect = Rect(
        search.left + floor(mask.bounds.left / sx).toInt(),
        search.top + floor(mask.bounds.top / sy).toInt(),
        (search.left + ceil(mask.bounds.right / sx).toInt()).coerceAtMost(search.right),
        (search.top + ceil(mask.bounds.bottom / sy).toInt()).coerceAtMost(search.bottom),
    )
    val pixels = IntArray(rect.width() * rect.height())
    page.getPixels(pixels, 0, rect.width(), rect.left, rect.top, rect.width(), rect.height())
    for (y in 0 until rect.height()) {
        val maskY = ((rect.top + y - search.top) * sy).toInt().coerceIn(0, height - 1)
        for (x in 0 until rect.width()) {
            val maskX = ((rect.left + x - search.left) * sx).toInt().coerceIn(0, width - 1)
            if (!mask.included[maskY * width + maskX]) pixels[y * rect.width() + x] = 0
        }
    }
    return BubbleCutout(
        Bitmap.createBitmap(pixels, rect.width(), rect.height(), Bitmap.Config.ARGB_8888),
        BubbleBox(
            rect.left.toFloat() / page.width,
            rect.top.toFloat() / page.height,
            rect.right.toFloat() / page.width,
            rect.bottom.toFloat() / page.height,
        ),
    )
}

private fun sampleBubbleMask(
    page: Bitmap,
    text: BubbleBox,
    horizontalPadding: Float,
    verticalPadding: Float,
): BubbleMaskSample? {
    val search = pixelBounds(
        page,
        BubbleBox(
            (text.left - text.width * horizontalPadding).coerceAtLeast(0f),
            (text.top - text.height * verticalPadding).coerceAtLeast(0f),
            (text.right + text.width * horizontalPadding).coerceAtMost(1f),
            (text.bottom + text.height * verticalPadding).coerceAtMost(1f),
        ),
    )
    val crop = Bitmap.createBitmap(page, search.left, search.top, search.width(), search.height())
    val scale = minOf(1f, 360f / max(search.width(), search.height()))
    val sample = Bitmap.createScaledBitmap(
        crop,
        (search.width() * scale).roundToInt().coerceAtLeast(1),
        (search.height() * scale).roundToInt().coerceAtLeast(1),
        true,
    )
    val width = sample.width
    val height = sample.height
    val sx = width.toFloat() / search.width()
    val sy = height.toFloat() / search.height()
    val mask = try {
        val pixels = IntArray(width * height)
        sample.getPixels(pixels, 0, width, 0, 0, width, height)
        BubbleMask.find(
            pixels,
            width,
            height,
            BubbleIntBounds(
                ((text.left * page.width - search.left) * sx).toInt().coerceIn(0, width - 1),
                ((text.top * page.height - search.top) * sy).toInt().coerceIn(0, height - 1),
                ceil((text.right * page.width - search.left) * sx).toInt().coerceIn(1, width),
                ceil((text.bottom * page.height - search.top) * sy).toInt().coerceIn(1, height),
            ),
            BubbleEdges(search.left == 0, search.top == 0, search.right == page.width, search.bottom == page.height),
        )
    } finally {
        if (sample !== crop && sample !== page) sample.recycle()
        if (crop !== page) crop.recycle()
    }
    return mask?.let { BubbleMaskSample(it, search, width, height) }
}

private data class BubbleMaskSample(val mask: BubbleMask, val search: Rect, val width: Int, val height: Int)

private fun pixelBounds(bitmap: Bitmap, box: BubbleBox): Rect {
    val left = floor(box.left * bitmap.width).toInt().coerceIn(0, bitmap.width - 1)
    val top = floor(box.top * bitmap.height).toInt().coerceIn(0, bitmap.height - 1)
    return Rect(
        left,
        top,
        ceil(box.right * bitmap.width).toInt().coerceIn(left + 1, bitmap.width),
        ceil(box.bottom * bitmap.height).toInt().coerceIn(top + 1, bitmap.height),
    )
}

internal data class BubbleIntBounds(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    val width: Int get() = right - left
    val height: Int get() = bottom - top
}

internal data class BubbleEdges(val left: Boolean, val top: Boolean, val right: Boolean, val bottom: Boolean)

internal data class BubbleMask(val bounds: BubbleIntBounds, val included: BooleanArray) {
    companion object {
        fun find(
            pixels: IntArray,
            width: Int,
            height: Int,
            text: BubbleIntBounds,
            pageEdges: BubbleEdges,
        ): BubbleMask? {
            if (text.width < 4 || text.height < 4) return null
            val tones = IntArray(pixels.size) { index ->
                val color = pixels[index]
                (77 * (color ushr 16 and 255) + 150 * (color ushr 8 and 255) + 29 * (color and 255)) shr 8
            }
            val histogram = IntArray(16)
            for (y in text.top until text.bottom) {
                for (x in text.left until text.right) histogram[tones[y * width + x] / 16]++
            }
            val tone = histogram.indices.maxBy { histogram[it] } * 16 + 8
            val visited = BooleanArray(pixels.size)
            val queue = IntArray(pixels.size)
            var best: BubbleMask? = null
            var bestSize = 0
            for (y in text.top until text.bottom) {
                for (x in text.left until text.right) {
                    val seed = y * width + x
                    if (visited[seed] || abs(tones[seed] - tone) > 42) continue
                    val size = flood(seed, width, height, visited, queue) { abs(tones[it] - tone) <= 42 }
                    if (size <= bestSize || size > pixels.size * .92f) continue
                    val bounds = componentBounds(queue, size, width, height)
                    if (!containsText(bounds, text) || touchesSearchEdge(bounds, width, height, pageEdges)) continue
                    if (size * 3 < bounds.width * bounds.height || size < text.width * text.height / 2) continue
                    val inside = BooleanArray(pixels.size)
                    for (index in 0 until size) inside[queue[index]] = true
                    best = fillOutline(inside, bounds, width, height)
                    bestSize = size
                }
            }
            return best
        }

        private fun componentBounds(queue: IntArray, size: Int, width: Int, height: Int): BubbleIntBounds {
            var left = width
            var top = height
            var right = 0
            var bottom = 0
            for (index in 0 until size) {
                val x = queue[index] % width
                val y = queue[index] / width
                left = minOf(left, x)
                top = minOf(top, y)
                right = maxOf(right, x + 1)
                bottom = maxOf(bottom, y + 1)
            }
            return BubbleIntBounds(left, top, right, bottom)
        }

        private fun containsText(bounds: BubbleIntBounds, text: BubbleIntBounds): Boolean {
            val padX = text.width / 8
            val padY = text.height / 8
            return bounds.left <= text.left + padX && bounds.top <= text.top + padY &&
                bounds.right >= text.right - padX && bounds.bottom >= text.bottom - padY
        }

        private fun touchesSearchEdge(bounds: BubbleIntBounds, width: Int, height: Int, edges: BubbleEdges): Boolean =
            (bounds.left == 0 && !edges.left) || (bounds.top == 0 && !edges.top) ||
                (bounds.right == width && !edges.right) || (bounds.bottom == height && !edges.bottom)

        private fun fillOutline(inside: BooleanArray, bounds: BubbleIntBounds, width: Int, height: Int): BubbleMask {
            val outside = BooleanArray(inside.size)
            val queue = IntArray(inside.size)
            fun markOutside(index: Int) {
                if (!inside[index] && !outside[index]) flood(index, width, height, outside, queue) { !inside[it] }
            }
            for (x in 0 until width) {
                markOutside(x)
                markOutside((height - 1) * width + x)
            }
            for (y in 0 until height) {
                markOutside(y * width)
                markOutside(y * width + width - 1)
            }
            val rim = (minOf(bounds.width, bounds.height) / 45).coerceIn(1, 3)
            val expanded = BubbleIntBounds(
                (bounds.left - rim).coerceAtLeast(0),
                (bounds.top - rim).coerceAtLeast(0),
                (bounds.right + rim).coerceAtMost(width),
                (bounds.bottom + rim).coerceAtMost(height),
            )
            val included = BooleanArray(inside.size)
            // Fill enclosed lettering and retain a narrow rim of the source outline.
            for (y in expanded.top until expanded.bottom) {
                for (x in expanded.left until expanded.right) {
                    included[y * width + x] = (-rim..rim).any { offset ->
                        val dx = (x + offset).coerceIn(0, width - 1)
                        val dy = (y + offset).coerceIn(0, height - 1)
                        !outside[y * width + dx] || !outside[dy * width + x]
                    }
                }
            }
            return BubbleMask(expanded, included)
        }

        internal inline fun flood(
            seed: Int,
            width: Int,
            height: Int,
            visited: BooleanArray,
            queue: IntArray,
            accepts: (Int) -> Boolean,
        ): Int {
            var head = 0
            var tail = 1
            queue[0] = seed
            visited[seed] = true
            while (head < tail) {
                val index = queue[head++]
                val x = index % width
                val y = index / width
                if (x > 0 && !visited[index - 1] && accepts(index - 1)) {
                    visited[index - 1] = true
                    queue[tail++] = index - 1
                }
                if (x < width - 1 && !visited[index + 1] && accepts(index + 1)) {
                    visited[index + 1] = true
                    queue[tail++] = index + 1
                }
                if (y > 0 && !visited[index - width] && accepts(index - width)) {
                    visited[index - width] = true
                    queue[tail++] = index - width
                }
                if (y < height - 1 && !visited[index + width] && accepts(index + width)) {
                    visited[index + width] = true
                    queue[tail++] = index + width
                }
            }
            return tail
        }
    }
}
