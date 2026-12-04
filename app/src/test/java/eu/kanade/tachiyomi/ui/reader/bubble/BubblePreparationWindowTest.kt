package eu.kanade.tachiyomi.ui.reader.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BubblePreparationWindowTest {
    @Test
    fun waitsUntilTheLastPreparedPageBeforeStartingTheNextBlock() {
        for (size in listOf(4, 8, 16)) {
            val planner = BubblePreparationWindow()
            assertEquals((1..size).toList(), planner.next(0, 40, size))
            for (page in 1 until size) assertNull(planner.next(page, 40, size))
            assertEquals((size + 1..size * 2).toList(), planner.next(size, 40, size))
            assertNull(planner.next(size - 1, 40, size))
        }
    }

    @Test
    fun wholeChapterPrioritizesThePagesAfterTheCurrentOneAndRunsOnce() {
        val planner = BubblePreparationWindow()
        assertEquals(listOf(4, 5, 0, 1, 2), planner.next(3, 6, null))
        assertNull(planner.next(4, 6, null))
    }
}
