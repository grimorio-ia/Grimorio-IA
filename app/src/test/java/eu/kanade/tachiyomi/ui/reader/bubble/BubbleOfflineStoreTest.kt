package eu.kanade.tachiyomi.ui.reader.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BubbleOfflineStoreTest {
    @Test
    fun preparedPageUsesOnlyItsMatchingImageAndKeepsAnEmptyResult() {
        val region = BubbleDetection(BubbleKind.TEXT, BubbleBox(.1f, .2f, .3f, .4f), .95f)
        val chapter = PreparedBubbleChapter(
            version = 1,
            revision = "chapter-file",
            pages = listOf(
                PreparedBubblePage("image-one", listOf(region)),
                PreparedBubblePage("image-two", emptyList()),
            ),
        )

        assertEquals(listOf(region), chapter.regions(0, "image-one"))
        assertEquals(emptyList<BubbleDetection>(), chapter.regions(1, "image-two"))
        assertNull(chapter.regions(0, "new-image"))
        assertNull(chapter.regions(0, "image-two"))
    }
}
