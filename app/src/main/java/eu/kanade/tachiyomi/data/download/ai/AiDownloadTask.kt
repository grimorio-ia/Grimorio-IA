package eu.kanade.tachiyomi.data.download.ai

import eu.kanade.tachiyomi.data.download.QueuedChapterFile
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonIgnoreUnknownKeys

internal const val LOCAL_GPU_SCALE = 2

// Keep X4 readable for archives and queue entries created by the previous preview.
@Serializable
internal enum class LocalAiScale(val factor: Int) {
    X2(LOCAL_GPU_SCALE),
    X4(4),
}

@Serializable
internal enum class AiOutput(val extension: String) {
    JPEG("jpg"),
    PNG("png"),
    WEBP("webp"),
    ;

    companion object {
        val localFormats = listOf(JPEG, PNG)
    }
}

// Older archives and queues can contain settings for bundled Bubble Zoom preparation.
@OptIn(ExperimentalSerializationApi::class)
@JsonIgnoreUnknownKeys
@Serializable
internal data class AiDownloadSettings(
    val remote: Boolean,
    val model: ReaderPreferences.RemoteAiModel,
    val width: Int,
    val output: AiOutput = AiOutput.JPEG,
    val keepOriginal: Boolean = true,
    val reuse: Boolean = true,
    val localScale: LocalAiScale = LocalAiScale.X2,
    val wholeChapter: Boolean = false,
    val receiveWhileProcessing: Boolean = false,
) {
    val scale: Int get() = if (remote) model.companionScale else localScale.factor

    fun forDownload(): AiDownloadSettings = if (!remote && localScale != LocalAiScale.X2) {
        copy(localScale = LocalAiScale.X2)
    } else {
        this
    }
}

@Serializable
internal enum class AiTaskState { QUEUED, PAUSED, WAITING, FAILED, COMPLETE }

internal enum class AiStage { ORIGINALS, PROCESSING, RECEIVING, ARCHIVING, VALIDATING, COMPLETE }

@Serializable
internal data class AiDownloadTask(
    val id: String,
    val mangaId: Long,
    val chapterId: Long,
    val title: String,
    val chapter: String,
    val settings: AiDownloadSettings,
    val state: AiTaskState = AiTaskState.QUEUED,
    val error: String? = null,
    val revision: Long = 0,
    val originalAvailable: Boolean? = null,
    val batchId: String? = null,
    val savedFiles: List<QueuedChapterFile> = emptyList(),
    val protectedMode: Boolean = false,
    val retryAt: Long? = null,
)

internal fun AiDownloadTask.hasRevision(task: AiDownloadTask): Boolean = id == task.id && revision == task.revision &&
    state == task.state

internal data class AiProgress(val id: String, val stage: AiStage, val done: Int = 0, val total: Int = 0)

@Serializable
internal data class AiArchiveMetadata(val settings: AiDownloadSettings, val pipeline: String?, val pageCount: Int)
