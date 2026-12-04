package eu.kanade.tachiyomi.ui.reader.bubble

import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class BubbleZoomStateTest {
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
