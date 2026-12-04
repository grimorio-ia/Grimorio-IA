package eu.kanade.tachiyomi.ui.reader.bubble

internal class BubblePreparationWindow {
    private var preparedUntil = -1
    private var started = false

    fun next(current: Int, total: Int, batchSize: Int?): List<Int>? {
        if (current !in 0 until total) return null
        if (batchSize == null) {
            if (started) return null
            started = true
            return ((current + 1 until total) + (0 until current)).takeIf { it.isNotEmpty() }
        }
        if (current < preparedUntil || current == total - 1) return null

        preparedUntil = (current + batchSize).coerceAtMost(total - 1)
        return (current + 1..preparedUntil).toList()
    }
}
