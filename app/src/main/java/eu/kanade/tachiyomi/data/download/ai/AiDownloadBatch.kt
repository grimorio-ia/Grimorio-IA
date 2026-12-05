package eu.kanade.tachiyomi.data.download.ai

import kotlinx.coroutines.delay

internal data class AiDownloadBatchStatus(val completed: Boolean, val readyPages: Set<Int> = emptySet())

internal suspend fun receiveAiDownloadBatch(
    pageIndexes: Set<Int>,
    receiveWhileProcessing: Boolean,
    readStatus: suspend () -> AiDownloadBatchStatus,
    waitForUpdate: suspend () -> Unit = { delay(500) },
    receive: suspend (Int) -> Unit,
) {
    val remaining = pageIndexes.toMutableSet()
    var idlePolls = 0
    while (idlePolls < 1200) {
        val status = readStatus()
        if (status.completed) {
            remaining.forEach { receive(it) }
            return
        }
        val available = if (receiveWhileProcessing) remaining.filter { it in status.readyPages } else emptyList()
        if (available.isEmpty()) {
            idlePolls++
            waitForUpdate()
        } else {
            for (index in available) {
                receive(index)
                remaining.remove(index)
            }
            idlePolls = 0
        }
    }
    error("Timed out waiting for Companion inference")
}
