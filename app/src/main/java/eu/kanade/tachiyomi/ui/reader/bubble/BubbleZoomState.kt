package eu.kanade.tachiyomi.ui.reader.bubble

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage

internal class BubbleZoomState {
    var page by mutableStateOf<ReaderPage?>(null)
        private set
    var backend by mutableStateOf<BubbleBackend?>(null)
        private set
    var index by mutableIntStateOf(0)
        private set
    var count by mutableStateOf<Int?>(null)
        private set

    fun selectPage(value: ReaderPage?) {
        if (page === value) return
        page = value
        reset()
    }

    fun selectBackend(value: BubbleBackend?) {
        if (backend == value) return
        backend = value
        reset()
    }

    fun setResult(page: ReaderPage, backend: BubbleBackend, count: Int) {
        if (this.page === page && this.backend == backend) {
            this.count = count
        }
    }

    fun advance(): Boolean {
        val size = count ?: return page != null
        if (index + 1 >= size) return false
        index++
        return true
    }

    private fun reset() {
        index = 0
        count = null
    }
}
