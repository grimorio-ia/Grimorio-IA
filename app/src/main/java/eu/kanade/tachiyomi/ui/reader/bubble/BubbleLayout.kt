package eu.kanade.tachiyomi.ui.reader.bubble

import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

@Serializable
internal data class BubbleBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = right - left
    val height: Float get() = bottom - top
    val centerX: Float get() = (left + right) / 2
    val centerY: Float get() = (top + bottom) / 2
    val area: Float get() = width * height

    fun overlap(other: BubbleBox): Float =
        max(0f, min(right, other.right) - max(left, other.left)) *
            max(0f, min(bottom, other.bottom) - max(top, other.top))

    fun contains(x: Float, y: Float): Boolean = x in left..right && y in top..bottom

    fun padded(): BubbleBox {
        val horizontal = max(.012f, width * .18f)
        val vertical = max(.009f, height * .22f)
        return BubbleBox(
            (left - horizontal).coerceAtLeast(0f),
            (top - vertical).coerceAtLeast(0f),
            (right + horizontal).coerceAtMost(1f),
            (bottom + vertical).coerceAtMost(1f),
        )
    }

    companion object {
        fun read(left: Float, top: Float, right: Float, bottom: Float): BubbleBox? {
            if (!left.isFinite() || !top.isFinite() || !right.isFinite() || !bottom.isFinite()) return null
            val box = BubbleBox(
                left.coerceIn(0f, 1f),
                top.coerceIn(0f, 1f),
                right.coerceIn(0f, 1f),
                bottom.coerceIn(0f, 1f),
            )
            return box.takeIf { it.width > 0f && it.height > 0f }
        }
    }
}

@Serializable
internal enum class BubbleKind { PANEL, TEXT }

@Serializable
internal data class BubbleDetection(val kind: BubbleKind, val box: BubbleBox, val score: Float)

internal object BubbleLayout {
    fun readingOrder(detections: List<BubbleDetection>, rightToLeft: Boolean): List<BubbleBox> {
        val panels = deduplicate(detections, BubbleKind.PANEL, .75f)
        val textBoxes = deduplicate(detections, BubbleKind.TEXT, .63f)
        val texts = textBoxes.filterNot { containsSeparateLines(it, textBoxes) }
        val byPanel = texts.groupBy { text ->
            panels.filter { it.overlap(text) >= text.area * .65f }
                .minByOrNull { it.area }
        }
        val groups = byPanel.flatMap { (panel, members) ->
            if (panel != null) listOf(Group(panel, members)) else members.map { Group(it, listOf(it)) }
        }
        return order(groups, Group::bounds, rightToLeft).flatMap { group ->
            order(group.members, { it }, rightToLeft)
        }
    }

    fun hit(boxes: List<BubbleBox>, x: Float, y: Float): Int? = boxes.indices
        .filter { boxes[it].padded().contains(x, y) }
        .minByOrNull { abs(boxes[it].centerX - x) + abs(boxes[it].centerY - y) }

    private fun containsSeparateLines(box: BubbleBox, candidates: List<BubbleBox>): Boolean {
        val children = candidates.filter { it.area < box.area * .75f && box.overlap(it) >= it.area * .92f }
        return children.any { first ->
            children.any { second ->
                first !== second && first.overlap(second) <= min(first.area, second.area) * .15f &&
                    first.area + second.area >= box.area * .45f
            }
        }
    }

    private fun deduplicate(detections: List<BubbleDetection>, kind: BubbleKind, threshold: Float): List<BubbleBox> {
        val kept = mutableListOf<BubbleBox>()
        detections.filter { it.kind == kind && it.score.isFinite() }
            .sortedByDescending { it.score }
            .take(160)
            .forEach { candidate ->
                val box = candidate.box
                val duplicate = kept.any { existing ->
                    val intersection = existing.overlap(box)
                    val union = existing.area + box.area - intersection
                    intersection / union >= threshold
                }
                if (!duplicate) kept += box
            }
        return kept
    }

    private fun <T> order(items: List<T>, box: (T) -> BubbleBox, rightToLeft: Boolean): List<T> {
        if (items.size < 2) return items
        val rows = cut(items, { box(it).top }, { box(it).bottom }, .006f)
        if (rows != null) {
            return order(rows.first, box, rightToLeft) + order(rows.second, box, rightToLeft)
        }
        val columns = cut(items, { box(it).left }, { box(it).right }, .012f)
        if (columns != null) {
            val first = if (rightToLeft) columns.second else columns.first
            val second = if (rightToLeft) columns.first else columns.second
            return order(first, box, rightToLeft) + order(second, box, rightToLeft)
        }
        val pending = items.sortedWith(compareBy({ box(it).top }, { box(it).left })).toMutableList()
        val result = mutableListOf<T>()
        while (pending.isNotEmpty()) {
            val anchor = box(pending.first())
            val row = pending.filter {
                val candidate = box(it)
                min(anchor.bottom, candidate.bottom) - max(anchor.top, candidate.top) >=
                    min(anchor.height, candidate.height) * .35f
            }
            result += row.sortedBy { box(it).centerX * if (rightToLeft) -1 else 1 }
            pending.removeAll(row.toSet())
        }
        return result
    }

    private fun <T> cut(
        items: List<T>,
        start: (T) -> Float,
        end: (T) -> Float,
        minimumGap: Float,
    ): Pair<List<T>, List<T>>? {
        val sorted = items.sortedBy(start)
        var edge = end(sorted.first())
        var widestGap = minimumGap
        var split = 0
        for (index in 1 until sorted.size) {
            val item = sorted[index]
            val gap = start(item) - edge
            if (gap > widestGap) {
                widestGap = gap
                split = index
            }
            edge = max(edge, end(item))
        }
        return if (split > 0) sorted.take(split) to sorted.drop(split) else null
    }

    private data class Group(val bounds: BubbleBox, val members: List<BubbleBox>)
}
