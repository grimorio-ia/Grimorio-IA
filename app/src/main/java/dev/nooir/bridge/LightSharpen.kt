package dev.nooir.bridge

import kotlin.math.abs

internal object LightSharpen {
    private const val NOISE_THRESHOLD = 4
    private const val MAX_ADJUSTMENT = 12

    fun apply(pixels: IntArray, width: Int, height: Int, checkActive: () -> Unit) {
        require(width > 0 && height > 0 && width.toLong() * height == pixels.size.toLong())
        if (width < 3 || height < 3) return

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
                val change = (difference / 3).coerceIn(-MAX_ADJUSTMENT, MAX_ADJUSTMENT)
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
