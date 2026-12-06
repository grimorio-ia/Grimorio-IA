package dev.nooir.bridge

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Test

class AreaDownsamplerTest {
    @Test
    fun `reducing a two by two block averages all source pixels`() {
        val input = intArrayOf(0xFF000000.toInt(), -1, -1, -1)

        val pixels = AreaDownsampler.resize(2, 2, 1, 1) { y, row ->
            input.copyInto(row, startIndex = y * 2, endIndex = (y + 1) * 2)
        }

        assertArrayEquals(intArrayOf(0xFFBFBFBF.toInt()), pixels)
    }

    @Test
    fun `fractional sampling weights both axes and composites transparency over white`() {
        val input = intArrayOf(
            0xFF000000.toInt(), 0xFF000000.toInt(), 0xFF000000.toInt(),
            0, 0, 0,
            0, 0, 0,
        )

        val pixels = AreaDownsampler.resize(3, 3, 2, 2) { y, row ->
            input.copyInto(row, startIndex = y * 3, endIndex = (y + 1) * 3)
        }

        assertArrayEquals(intArrayOf(0xFF555555.toInt(), 0xFF555555.toInt(), -1, -1), pixels)
    }
}
