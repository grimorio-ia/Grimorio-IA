package eu.kanade.tachiyomi.ui.reader.bubble

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertNull
import org.junit.jupiter.api.Test

class BubbleRecoveryTest {
    @Test
    fun requiresAnOutlineAndAHigherConfidenceDetectionOfTheSameText() {
        val missed = text(BubbleBox(.26f, .69f, .34f, .74f), .32f)
        val confirmed = text(BubbleBox(.25f, .68f, .35f, .75f), .67f)
        val existing = text(BubbleBox(.09f, .20f, .23f, .28f), .78f)
        val adjacent = text(BubbleBox(.39f, .65f, .48f, .71f), .81f)
        val primary = listOf(missed, existing, adjacent.copy(score = .39f))
        val scan = checkNotNull(BubbleRecovery.plan(primary, .73f) { it == missed.box })

        assertEquals(BubbleBox(0f, 0f, .55f, 1f), scan.window)
        assertEquals(listOf(missed.box), scan.candidates)
        assertEquals(
            listOf(existing, confirmed),
            BubbleRecovery.merge(primary, scan, listOf(adjacent, confirmed, confirmed.copy(score = .53f))),
        )
        assertEquals(listOf(existing), BubbleRecovery.merge(primary, scan, listOf(confirmed.copy(score = .49f))))
    }

    @Test
    fun skipsTheExtraScanForDuplicatesAndTextOutsideThePanels() {
        val main = text(BubbleBox(.23f, .26f, .35f, .33f), .83f)
        val panel = BubbleDetection(BubbleKind.PANEL, BubbleBox(.02f, .10f, .52f, .65f), .90f)
        val outside = text(BubbleBox(.64f, .20f, .79f, .30f), .37f)
        val duplicate = main.copy(score = .33f)

        assertNull(
            BubbleRecovery.plan(listOf(panel, main, outside, duplicate), .73f) {
                error("No candidate should reach the contour check")
            },
        )
    }

    private fun text(box: BubbleBox, score: Float) = BubbleDetection(BubbleKind.TEXT, box, score)
}
