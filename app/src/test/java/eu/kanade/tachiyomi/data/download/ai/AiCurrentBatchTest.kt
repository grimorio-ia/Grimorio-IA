package eu.kanade.tachiyomi.data.download.ai

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AiCurrentBatchTest {

    @Test
    fun onlyCurrentBatchCompletionsBelongToTheActiveGroup() {
        val items = listOf(
            task("previous", "previous-batch", AiTaskState.COMPLETE),
            task("previous-legacy", null, AiTaskState.COMPLETE),
            task("active-complete", "active-batch", AiTaskState.COMPLETE),
            task("active-paused", "active-batch", AiTaskState.PAUSED),
            task("active-legacy", null, AiTaskState.QUEUED),
        )
        assertEquals(listOf("active-complete", "active-paused", "active-legacy"), currentAiBatch(items).map { it.id })
    }

    @Test
    fun completedSeriesCanStillBeInspected() {
        val finished = listOf(task("previous", "previous-batch", AiTaskState.COMPLETE))
        assertEquals(finished, currentAiBatch(finished))
    }

    private fun task(id: String, batch: String?, state: AiTaskState) = AiDownloadTask(
        id = id,
        mangaId = 1,
        chapterId = 2,
        title = "Example",
        chapter = "Chapter",
        settings = AiDownloadSettings(false, ReaderPreferences.RemoteAiModel.FAST, 0),
        state = state,
        batchId = batch,
    )
}
