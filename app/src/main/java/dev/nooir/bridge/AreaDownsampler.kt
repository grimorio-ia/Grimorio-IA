package dev.nooir.bridge

import kotlin.math.min

/** Reduces both axes using the area covered by each source pixel. */
internal object AreaDownsampler {
    fun resize(
        sourceWidth: Int,
        sourceHeight: Int,
        width: Int,
        height: Int,
        readRow: (Int, IntArray) -> Unit,
    ): IntArray {
        require(width in 1..sourceWidth && height in 1..sourceHeight)
        val input = IntArray(sourceWidth)
        val horizontal = IntArray(width * 3)
        val sums = LongArray(width * 3)
        val output = IntArray(width * height)
        val area = sourceWidth.toLong() * sourceHeight
        var previousRow = -1

        for (y in 0 until height) {
            sums.fill(0)
            val top = y.toLong() * sourceHeight
            val bottom = top + sourceHeight
            var cursor = top
            while (cursor < bottom) {
                val row = (cursor / height).toInt()
                if (previousRow != row) {
                    readRow(row, input)
                    reduceRow(input, width, horizontal)
                    previousRow = row
                }
                val next = min(bottom, (row + 1L) * height)
                val weight = next - cursor
                for (i in sums.indices) sums[i] += horizontal[i] * weight
                cursor = next
            }
            for (x in 0 until width) {
                val i = x * 3
                val red = ((sums[i] + area / 2) / area).toInt()
                val green = ((sums[i + 1] + area / 2) / area).toInt()
                val blue = ((sums[i + 2] + area / 2) / area).toInt()
                output[y * width + x] = (0xFF shl 24) or (red shl 16) or (green shl 8) or blue
            }
        }
        return output
    }

    private fun reduceRow(input: IntArray, width: Int, output: IntArray) {
        for (x in 0 until width) {
            var cursor = x.toLong() * input.size
            val right = cursor + input.size
            var red = 0
            var green = 0
            var blue = 0
            while (cursor < right) {
                val index = (cursor / width).toInt()
                val next = min(right, (index + 1L) * width)
                val weight = (next - cursor).toInt()
                val pixel = input[index]
                val alpha = pixel ushr 24
                red += onWhite(pixel ushr 16 and 255, alpha) * weight
                green += onWhite(pixel ushr 8 and 255, alpha) * weight
                blue += onWhite(pixel and 255, alpha) * weight
                cursor = next
            }
            val i = x * 3
            output[i] = red
            output[i + 1] = green
            output[i + 2] = blue
        }
    }

    private fun onWhite(channel: Int, alpha: Int): Int = 255 - ((255 - channel) * alpha + 127) / 255
}
