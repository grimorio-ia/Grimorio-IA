package eu.kanade.tachiyomi.ui.reader.upscale

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class LocalAiPrefetchWindowTest {

    @Test
    fun onlyTheLastPageStartsAnotherBlock() {
        for (block in listOf(4, 8, 16)) {
            val first = localAiPrefetchWindow(9, 80, block, null)
            assertEquals(10..(9 + block), first)
            assertEquals(first, localAiPrefetchWindow(10, 80, block, first))
            assertEquals(first, localAiPrefetchWindow(7, 80, block, first))
            assertEquals(
                (10 + block)..(9 + block * 2),
                localAiPrefetchWindow(first.last, 80, block, first),
            )
        }
    }

    @Test
    fun chapterAndFinalBlockStayBounded() {
        val finalBlock = localAiPrefetchWindow(17, 19, 8, null)
        assertEquals(18..19, finalBlock)
        assertEquals(finalBlock, localAiPrefetchWindow(19, 19, 8, finalBlock))
        val remaining = localAiPrefetchWindow(3, 19, null, null)
        assertEquals(3..19, remaining)
        assertEquals(remaining, localAiPrefetchWindow(7, 19, null, remaining))
    }
}
