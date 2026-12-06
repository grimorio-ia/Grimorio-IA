package dev.nooir.bridge

import kotlin.math.abs

enum class SharpeningLevel(internal val strength: Int, internal val maxAdjustment: Int) {
    OFF(0, 0),
    LIGHT(1, 12),
    MEDIUM(2, 22),
    STRONG(3, 32),
}

internal object ImageSharpen {
    private const val NOISE_THRESHOLD = 4

    fun apply(pixels: IntArray, width: Int, height: Int, level: SharpeningLevel, checkActive: () -> Unit) {
        require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
        if (level == SharpeningLevel.OFF || width < 3 || height < 3) return
        val strength = level.strength
        val limit = level.maxAdjustment

        // Keep the original luminance of three rows while updating RGB in place.
        var previous = IntArray(width)
        var current = IntArray(width)
        var next = IntArray(width)
        readRow(pixels, 0, previous)
        readRow(pixels, width, current)
        for (y in 1 until height - 1) {
            checkActive()
            val start = y * width
            readRow(pixels, start + width, next)
            for (x in 1 until width - 1) {
                val neighborAverage = (current[x - 1] + current[x + 1] + previous[x] + next[x] + 2) / 4
                val difference = current[x] - neighborAverage
                if (abs(difference) <= NOISE_THRESHOLD) continue

                val index = start + x
                val pixel = pixels[index]
                val red = (pixel ushr 16) and 0xFF
                val green = (pixel ushr 8) and 0xFF
                val blue = pixel and 0xFF
                // A shared adjustment keeps channel differences intact, even near saturation.
                val change = (difference * strength / 3).coerceIn(-limit, limit)
                    .coerceIn(-minOf(red, green, blue), 255 - maxOf(red, green, blue))
                pixels[index] = (pixel and 0xFF000000.toInt()) or
                    ((red + change) shl 16) or ((green + change) shl 8) or (blue + change)
            }
            val reuse = previous
            previous = current
            current = next
            next = reuse
        }
    }

    private fun readRow(pixels: IntArray, start: Int, row: IntArray) {
        for (x in row.indices) {
            val pixel = pixels[start + x]
            val red = (pixel ushr 16) and 0xFF
            val green = (pixel ushr 8) and 0xFF
            val blue = pixel and 0xFF
            row[x] = (299 * red + 587 * green + 114 * blue) / 1000
        }
    }
}
