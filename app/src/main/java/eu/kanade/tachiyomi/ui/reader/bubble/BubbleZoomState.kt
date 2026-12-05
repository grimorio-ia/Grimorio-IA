package eu.kanade.tachiyomi.ui.reader.bubble

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

internal enum class BubbleContourStatus { PREPARING, APPLIED, STANDARD, UNAVAILABLE }

internal class BubbleZoomState {
    var page by mutableStateOf<ReaderPage?>(null)
        private set
    var backend by mutableStateOf<BubbleBackend?>(null)
        private set
    var index by mutableIntStateOf(0)
        private set
    var count by mutableStateOf<Int?>(null)
        private set
    var contourStatus by mutableStateOf<BubbleContourStatus?>(null)
        private set

    private var showLastOnNextPage = false
    private var selectingLast = false

    fun selectPage(value: ReaderPage?) {
        if (page === value) return
        page = value
        reset()
        selectingLast = value != null && showLastOnNextPage
        if (value != null) showLastOnNextPage = false
    }

    fun selectBackend(value: BubbleBackend?) {
        if (backend == value) return
        backend = value
        selectingLast = false
        showLastOnNextPage = false
        reset()
    }

    fun setResult(page: ReaderPage, backend: BubbleBackend, count: Int) {
        if (this.page === page && this.backend == backend) {
            this.count = count
            val last = (count - 1).coerceAtLeast(0)
            val next = if (selectingLast) last else index.coerceAtMost(last)
            if (next != index || count == 0) contourStatus = null
            index = next
            selectingLast = false
        }
    }

    fun reportContour(page: ReaderPage, backend: BubbleBackend, index: Int, status: BubbleContourStatus?) {
        if (this.page === page && this.backend == backend && this.index == index) {
            contourStatus = status
        }
    }

    fun advance(): Boolean {
        val size = count ?: return page != null
        if (index + 1 >= size) return false
        index++
        contourStatus = null
        return true
    }

    fun retreat(moveToPreviousPage: () -> Boolean) {
        if (count == null && page != null) return
        if (index > 0) {
            index--
            contourStatus = null
            return
        }
        showLastOnNextPage = true
        if (!moveToPreviousPage()) showLastOnNextPage = false
    }

    private fun reset() {
        index = 0
        count = null
        contourStatus = null
    }
}
