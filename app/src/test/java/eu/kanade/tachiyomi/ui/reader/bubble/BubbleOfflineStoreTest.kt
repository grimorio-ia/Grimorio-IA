package eu.kanade.tachiyomi.ui.reader.bubble

import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BubbleOfflineStoreTest {
    @Test
    fun oldOfflineMetadataStillLoadsWithoutContours() {
        val stored = """{"version":1,"revision":"original","pages":[{"fingerprint":"page","regions":[]}]}"""
        val chapter = Json.decodeFromString<PreparedBubbleChapter>(stored)
        assertEquals(emptyList<BubbleDetection>(), chapter.regions(0, "page"))
        assertNull(chapter.contours(0, "page"))
        assertNull(chapter.pages.single().contours)
        val inspected = chapter.copy(pages = listOf(chapter.pages.single().copy(contours = emptyList())))
        assertEquals(emptyList<PreparedBubbleContour>(), inspected.contours(0, "page"))
    }

    @Test
    fun persistedContourIsBoundToTheMatchingPageFingerprint() {
        val box = BubbleBox(.1f, .2f, .3f, .4f)
        val cutout = PreparedBubbleContour(box, BubbleBox(0f, 0f, .5f, .6f), "encoded-mask")
        val chapter = PreparedBubbleChapter(
            version = 1,
            revision = "enhanced",
            pages = listOf(PreparedBubblePage("image", emptyList(), listOf(cutout))),
        )
        val saved = Json.decodeFromString<PreparedBubbleChapter>(Json.encodeToString(chapter))
        assertEquals(listOf(cutout), saved.contours(0, "image"))
        assertNull(saved.contours(0, "changed"))
        assertNull(saved.contours(1, "image"))
    }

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
