package eu.kanade.tachiyomi.ui.reader.bubble

import kotlin.math.min

internal object BubbleRecovery {
    const val TEXT_THRESHOLD = .40f
    const val CANDIDATE_THRESHOLD = .20f
    private const val STANDARD_CANDIDATE_THRESHOLD = .25f

    data class Scan(val window: BubbleBox, val candidates: List<BubbleDetection>)

    fun accepted(detections: List<BubbleDetection>): List<BubbleDetection> =
        detections.filter { it.kind != BubbleKind.TEXT || it.score >= TEXT_THRESHOLD }

    fun plan(
        detections: List<BubbleDetection>,
        aspectRatio: Float,
        hasOutline: (BubbleBox) -> Boolean,
    ): Scan? {
        val accepted = detections.filter { it.kind == BubbleKind.TEXT && it.score >= TEXT_THRESHOLD }
        val panels = detections.filter { it.kind == BubbleKind.PANEL }
        val candidates = detections.asSequence()
            .filter { it.kind == BubbleKind.TEXT && it.score in CANDIDATE_THRESHOLD..<TEXT_THRESHOLD }
            .sortedByDescending { it.score }
            .filter { it.box.area in 0.0004f..0.05f && it.box.width <= .35f }
            .filter { candidate -> accepted.none { smallerOverlap(candidate.box, it.box) >= .65f } }
            .filter { candidate ->
                if (candidate.score < STANDARD_CANDIDATE_THRESHOLD) {
                    hasPanelNeighbor(candidate.box, panels, accepted)
                } else {
                    panels.isEmpty() || panels.any { it.box.overlap(candidate.box) >= candidate.box.area * .55f }
                }
            }
            .take(6)
            .filter { hasOutline(it.box) }
            .toList()
        val anchor = candidates.firstOrNull() ?: return null
        val panel = if (anchor.score < STANDARD_CANDIDATE_THRESHOLD) containingPanel(anchor.box, panels) else null
        val window = panel?.let(::panelWindow) ?: stripWindow(anchor.box, aspectRatio)
        return Scan(window, candidates.filter { window.overlap(it.box) >= it.box.area * .92f })
    }

    private fun stripWindow(anchor: BubbleBox, aspectRatio: Float): BubbleBox {
        val cropWidth = .55f
        val preferredLeft = when {
            anchor.centerX < .40f -> 0f
            anchor.centerX > .60f -> 1f - cropWidth
            else -> (1f - cropWidth) / 2f
        }
        val left = preferredLeft.coerceIn(maxOf(0f, anchor.right - cropWidth), minOf(anchor.left, 1f - cropWidth))
        val cropHeight = (aspectRatio * 1.6f).coerceIn(anchor.height, 1f)
        val top = (anchor.centerY - cropHeight / 2f).coerceIn(0f, 1f - cropHeight)
        return BubbleBox(left, top, left + cropWidth, top + cropHeight)
    }

    private fun panelWindow(panel: BubbleBox): BubbleBox {
        val marginX = panel.width * .08f
        val marginY = panel.height * .08f
        return BubbleBox(
            (panel.left - marginX).coerceAtLeast(0f),
            (panel.top - marginY).coerceAtLeast(0f),
            (panel.right + marginX).coerceAtMost(1f),
            (panel.bottom + marginY).coerceAtMost(1f),
        )
    }

    fun merge(
        primary: List<BubbleDetection>,
        scan: Scan,
        secondary: List<BubbleDetection>,
    ): List<BubbleDetection> {
        val confirmed = accepted(primary).toMutableList()
        secondary.asSequence()
            .filter { it.kind == BubbleKind.TEXT && it.score >= CANDIDATE_THRESHOLD }
            .sortedByDescending { it.score }
            .forEach { detection ->
                val box = detection.box
                val matchesCandidate = scan.candidates.any { candidate ->
                    val intersection = candidate.box.overlap(box)
                    val agreement = intersection / (candidate.box.area + box.area - intersection)
                    when {
                        candidate.score < STANDARD_CANDIDATE_THRESHOLD -> detection.score >= .60f && agreement >= .70f
                        detection.score >= .50f -> smallerOverlap(candidate.box, box) >= .60f && agreement >= .32f
                        // The outline check already passed. Require close agreement when both scores are low.
                        else ->
                            candidate.score >= .35f && detection.score >= STANDARD_CANDIDATE_THRESHOLD &&
                                agreement >= .85f
                    }
                }
                if (matchesCandidate &&
                    confirmed.none { it.kind == BubbleKind.TEXT && smallerOverlap(it.box, box) >= .65f }
                ) {
                    confirmed += detection
                }
            }
        return confirmed
    }

    private fun hasPanelNeighbor(
        candidate: BubbleBox,
        panels: List<BubbleDetection>,
        confirmed: List<BubbleDetection>,
    ): Boolean {
        val panel = containingPanel(candidate, panels) ?: return false
        return confirmed.any { (_, text) ->
            val sideBySide = candidate.right <= text.left || text.right <= candidate.left
            val sharedHeight = min(candidate.bottom, text.bottom) - maxOf(candidate.top, text.top)
            sideBySide && sharedHeight >= min(candidate.height, text.height) * .50f &&
                containingPanel(text, panels) == panel
        }
    }

    private fun containingPanel(text: BubbleBox, panels: List<BubbleDetection>): BubbleBox? =
        panels.asSequence()
            .map { it.box }
            .filter { it.overlap(text) >= text.area * .85f }
            .minByOrNull { it.area }

    private fun smallerOverlap(a: BubbleBox, b: BubbleBox): Float = a.overlap(b) / min(a.area, b.area)
}
