package eu.kanade.tachiyomi.ui.reader.bubble

import kotlin.math.min

internal object BubbleRecovery {
    const val TEXT_THRESHOLD = .40f
    const val CANDIDATE_THRESHOLD = .25f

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
                panels.isEmpty() || panels.any { it.box.overlap(candidate.box) >= candidate.box.area * .55f }
            }
            .take(6)
            .filter { hasOutline(it.box) }
            .toList()
        val anchor = candidates.firstOrNull()?.box ?: return null
        val cropWidth = .55f
        val preferredLeft = when {
            anchor.centerX < .40f -> 0f
            anchor.centerX > .60f -> 1f - cropWidth
            else -> (1f - cropWidth) / 2f
        }
        val left = preferredLeft.coerceIn(maxOf(0f, anchor.right - cropWidth), minOf(anchor.left, 1f - cropWidth))
        val cropHeight = (aspectRatio * 1.6f).coerceIn(anchor.height, 1f)
        val top = (anchor.centerY - cropHeight / 2f).coerceIn(0f, 1f - cropHeight)
        val window = BubbleBox(left, top, left + cropWidth, top + cropHeight)
        return Scan(window, candidates.filter { window.overlap(it.box) >= it.box.area * .92f })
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
                    if (detection.score >= .50f) {
                        smallerOverlap(candidate.box, box) >= .60f && agreement >= .32f
                    } else {
                        // The outline check already passed. Require close agreement when both scores are low.
                        candidate.score >= .35f && agreement >= .85f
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

    private fun smallerOverlap(a: BubbleBox, b: BubbleBox): Float = a.overlap(b) / min(a.area, b.area)
}
