package eu.kanade.tachiyomi.ui.reader.bubble

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleZoomStateTest {
    @Test
    fun `a background contour cannot set the status of a different balloon`() {
        val page = ReaderPage(0)
        val engine = BubbleBackend.LOCAL_GPU
        val state = BubbleZoomState()
        state.selectBackend(engine)
        state.selectPage(page)
        state.setResult(page, engine, 2)
        state.reportContour(page, engine, 0, BubbleContourStatus.PREPARING)
        assertEquals(BubbleContourStatus.PREPARING, state.contourStatus)

        assertTrue(state.advance())
        assertNull(state.contourStatus)
        state.reportContour(page, engine, 0, BubbleContourStatus.APPLIED)
        assertNull(state.contourStatus)
        state.reportContour(page, engine, 1, BubbleContourStatus.STANDARD)
        assertEquals(BubbleContourStatus.STANDARD, state.contourStatus)

        state.selectPage(ReaderPage(1))
        state.reportContour(page, engine, 1, BubbleContourStatus.APPLIED)
        assertNull(state.contourStatus)
    }

    @Test
    fun `advancement waits for analysis and hands off after the final speech`() {
        val page = ReaderPage(0)
        val state = BubbleZoomState()
        state.selectPage(page)
        state.selectBackend(BubbleBackend.LOCAL_GPU)
        assertTrue(state.advance())
        assertEquals(0, state.index)
        state.setResult(page, BubbleBackend.LOCAL_GPU, 2)
        assertTrue(state.advance())
        assertEquals(1, state.index)
        assertFalse(state.advance())
    }

    @Test
    fun `retreat moves to the last balloon on the preceding page`() {
        val origin = ReaderPage(1)
        val previous = ReaderPage(0)
        val state = BubbleZoomState()
        state.selectBackend(BubbleBackend.LOCAL_GPU)
        state.selectPage(origin)
        state.setResult(origin, BubbleBackend.LOCAL_GPU, 2)
        assertTrue(state.advance())
        state.retreat { error("The previous balloon is on the current page") }
        assertEquals(0, state.index)
        state.retreat {
            state.selectPage(previous)
            true
        }
        state.setResult(previous, BubbleBackend.LOCAL_GPU, 3)
        assertEquals(2, state.index)
    }

    @Test
    fun `retreat at start of book does not change the next page starting point`() {
        val origin = ReaderPage(0)
        val next = ReaderPage(1)
        val state = BubbleZoomState()
        state.selectBackend(BubbleBackend.LOCAL_GPU)
        state.selectPage(origin)
        state.setResult(origin, BubbleBackend.LOCAL_GPU, 1)
        state.retreat { false }
        state.selectPage(next)
        state.setResult(next, BubbleBackend.LOCAL_GPU, 4)
        assertEquals(0, state.index)
    }

    @Test
    fun `switching the page or engine ignores results from the old analysis`() {
        val first = ReaderPage(0)
        val second = ReaderPage(1)
        val state = BubbleZoomState()
        state.selectPage(first)
        state.selectBackend(BubbleBackend.LOCAL_GPU)
        state.setResult(first, BubbleBackend.LOCAL_GPU, 2)
        assertTrue(state.advance())
        state.selectPage(second)
        state.selectBackend(BubbleBackend.COMPANION)
        state.setResult(first, BubbleBackend.LOCAL_GPU, 2)
        state.setResult(second, BubbleBackend.LOCAL_GPU, 2)
        assertNull(state.count)
        assertEquals(0, state.index)
        state.setResult(second, BubbleBackend.COMPANION, 0)
        assertFalse(state.advance())
    }
}
