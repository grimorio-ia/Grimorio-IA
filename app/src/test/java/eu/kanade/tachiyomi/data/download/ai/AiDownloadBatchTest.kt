package eu.kanade.tachiyomi.data.download.ai

import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test

class AiDownloadBatchTest {
    @Test
    fun `standard delivery waits for the whole batch`() = runBlocking {
        val events = mutableListOf<String>()
        val statuses = listOf(AiDownloadBatchStatus(false, setOf(4)), AiDownloadBatchStatus(true)).iterator()

        receiveAiDownloadBatch(
            pageIndexes = setOf(1, 4),
            receiveWhileProcessing = false,
            readStatus = { statuses.next().also { events += "status:${it.completed}" } },
            waitForUpdate = { events += "wait" },
            receive = { events += "page:$it" },
        )

        assertEquals(listOf("status:false", "wait", "status:true", "page:1", "page:4"), events)
    }

    @Test
    fun `progressive delivery downloads ready pages once even when an earlier page is pending`() = runBlocking {
        val events = mutableListOf<String>()
        val statuses = listOf(
            AiDownloadBatchStatus(false, setOf(4, 9)),
            AiDownloadBatchStatus(false, setOf(4, 9)),
            AiDownloadBatchStatus(false, setOf(1, 4)),
            AiDownloadBatchStatus(true),
        ).iterator()

        receiveAiDownloadBatch(
            pageIndexes = setOf(1, 4, 6),
            receiveWhileProcessing = true,
            readStatus = { statuses.next().also { events += "status:${it.completed}" } },
            waitForUpdate = { events += "wait" },
            receive = { events += "page:$it" },
        )

        assertEquals(
            listOf("status:false", "page:4", "status:false", "wait", "status:false", "page:1", "status:true", "page:6"),
            events,
        )
    }
}
