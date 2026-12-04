package eu.kanade.tachiyomi.ui.reader.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BubbleLayoutTest {
    @Test
    fun tallPanelKeepsItsSecondLineBeforeTheAdjacentPanels() {
        val topRight = BubbleBox(.66f, .12f, .81f, .19f)
        val bottomRight = BubbleBox(.71f, .67f, .84f, .74f)
        val topLeft = BubbleBox(.11f, .08f, .34f, .19f)
        val bottomLeft = BubbleBox(.16f, .60f, .31f, .69f)
        val detections = listOf(
            panel(.54f, .02f, .97f, .95f),
            panel(.03f, .03f, .49f, .48f),
            panel(.04f, .53f, .48f, .94f),
            text(topLeft),
            text(bottomLeft),
            text(bottomRight),
            text(topRight),
        )

        assertEquals(listOf(topRight, bottomRight, topLeft, bottomLeft), BubbleLayout.readingOrder(detections, true))
        assertEquals(listOf(topLeft, bottomLeft, topRight, bottomRight), BubbleLayout.readingOrder(detections, false))
    }

    @Test
    fun clipsEdgeTextAndKeepsItWhenThePageHasNoPanels() {
        val edge = checkNotNull(BubbleBox.read(-.02f, .16f, .18f, .30f))
        val next = BubbleBox(.40f, .50f, .60f, .63f)
        val duplicate = BubbleDetection(BubbleKind.TEXT, BubbleBox(0f, .17f, .18f, .30f), .6f)
        val ordered = BubbleLayout.readingOrder(listOf(duplicate, text(next), text(edge)), true)

        assertEquals(listOf(edge, next), ordered)
        assertEquals(0f, edge.padded().left)
        assertEquals(0, BubbleLayout.hit(ordered, .016f, .20f))
        assertNull(BubbleLayout.hit(ordered, .85f, .90f))
        assertNull(BubbleBox.read(Float.NaN, 0f, 1f, 1f))
    }

    @Test
    fun reversesHorizontallyAlignedTextWithoutChangingThePageDirectionSetting() {
        val left = BubbleBox(.09f, .20f, .29f, .31f)
        val right = BubbleBox(.66f, .22f, .91f, .35f)
        val detections = listOf(text(right), text(left))
        assertEquals(listOf(right, left), BubbleLayout.readingOrder(detections, true))
        assertEquals(listOf(left, right), BubbleLayout.readingOrder(detections, false))
    }

    @Test
    fun dropsACombinedDetectionWhenBothTextRegionsAreDetectedIndividually() {
        val top = BubbleBox(.30f, .08f, .44f, .14f)
        val middle = BubbleBox(.24f, .18f, .44f, .28f)
        val bottom = BubbleBox(.60f, .55f, .82f, .64f)
        val combined = BubbleBox(.23f, .07f, .45f, .29f)

        val detections = listOf(text(top), text(bottom), text(middle), text(combined).copy(score = .95f))

        assertEquals(listOf(top, middle, bottom), BubbleLayout.readingOrder(detections, true))
    }

    private fun text(box: BubbleBox) = BubbleDetection(BubbleKind.TEXT, box, .9f)

    private fun panel(left: Float, top: Float, right: Float, bottom: Float) =
        BubbleDetection(BubbleKind.PANEL, BubbleBox(left, top, right, bottom), .9f)
}
