package eu.kanade.tachiyomi.ui.reader.upscale

internal fun localAiPrefetchWindow(
    currentIndex: Int,
    lastIndex: Int,
    blockSize: Int?,
    previous: IntRange?,
): IntRange {
    val current = currentIndex.coerceIn(0, lastIndex)
    if (previous != null && (blockSize == null || current < previous.last || previous.last == lastIndex)) {
        return previous
    }
    if (blockSize == null) return current..lastIndex
    return (current + 1)..(current + blockSize).coerceAtMost(lastIndex)
}
