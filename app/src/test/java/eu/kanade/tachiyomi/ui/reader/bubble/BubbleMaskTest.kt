package eu.kanade.tachiyomi.ui.reader.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleMaskTest {
    private val width = 80
    private val height = 60
    private val text = BubbleIntBounds(28, 23, 52, 37)
    private val interior = BubbleEdges(false, false, false, false)

    @Test
    fun `AI contour excludes disconnected artwork around the main balloon`() {
        val pixels = IntArray(width * height) { 0xFF000000.toInt() }
        for (y in 18..41) {
            for (x in 24..55) pixels[y * width + x] = -1
        }
        for (y in 4..7) {
            for (x in 30..44) pixels[y * width + x] = -1
        }
        val mask = checkNotNull(contourAroundText(pixels, width, height, text))
        assertTrue(mask[29 * width + 37])
        assertFalse(mask[5 * width + 37])
    }

    @Test
    fun `closed irregular balloon keeps lettering and tail apart from the page`() {
        val pixels = balloon()
        val mask = checkNotNull(BubbleMask.find(pixels, width, height, text, interior))
        assertTrue(mask.included[30 * width + 40])
        assertTrue(mask.included[54 * width + 43])
        assertFalse(mask.included[55 * width + 60])
        assertFalse(mask.included[0])
    }

    @Test
    fun `open border falls back when the fill runs into the surrounding page`() {
        val pixels = balloon()
        for (y in 0 until 20) {
            for (x in 36..44) pixels[y * width + x] = -1
        }
        assertNull(BubbleMask.find(pixels, width, height, text, interior))
    }

    @Test
    fun `a real page edge can bound a cut balloon`() {
        val pixels = IntArray(width * height) { index ->
            val x = index % width
            val y = index / width
            if (x < 46 && y in 12..48) -1 else 0xFF222222.toInt()
        }
        val edgeText = BubbleIntBounds(2, 23, 25, 38)
        assertNull(BubbleMask.find(pixels, width, height, edgeText, interior))
        val mask =
            checkNotNull(BubbleMask.find(pixels, width, height, edgeText, BubbleEdges(true, false, false, false)))
        assertEquals(0, mask.bounds.left)
        assertTrue(mask.included[28 * width])
    }

    @Test
    fun `a flat page is left intact even when the search reaches every page edge`() {
        val pixels = IntArray(width * height) { -1 }
        assertNull(BubbleMask.find(pixels, width, height, text, BubbleEdges(true, true, true, true)))
    }

    private fun balloon(): IntArray = IntArray(width * height) { index ->
        val x = index % width
        val y = index / width
        val dx = (x - 40) / 29.0
        val dy = (y - 30) / 20.0
        val oval = dx * dx + dy * dy
        val tail = y in 47..55 && x >= 34 + (y - 47) && x <= 54 - (y - 47)
        val tailOutline = y in 46..56 && x >= 33 + (y - 47) && x <= 55 - (y - 47)
        when {
            x in 36..44 && y in 27..33 -> 0xFF101010.toInt()
            oval < .82 || tail -> -1
            oval <= 1.0 || tailOutline -> 0xFF202020.toInt()
            else -> -1
        }
    }
}
