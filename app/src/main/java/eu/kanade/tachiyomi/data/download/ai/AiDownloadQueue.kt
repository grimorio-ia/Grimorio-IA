package eu.kanade.tachiyomi.data.download.ai

import android.content.Context
import eu.kanade.tachiyomi.data.download.DownloadSourceLimited
import eu.kanade.tachiyomi.data.download.QueuedChapterFile
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.json.Json
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.util.UUID

class AiDownloadQueue internal constructor(private val context: Context) {
    private val store = context.getSharedPreferences("ai_download_queue", Context.MODE_PRIVATE)
    private val json = Json { ignoreUnknownKeys = true }
    private val mutableTasks = MutableStateFlow(
        store.getString("tasks", null)?.let { json.decodeFromString<List<AiDownloadTask>>(it) }.orEmpty().map { task ->
            if (task.state == AiTaskState.COMPLETE) task else task.copy(settings = task.settings.forDownload())
        },
    )
    internal val tasks = mutableTasks.asStateFlow()
    internal val progress = MutableStateFlow<AiProgress?>(null)

    internal fun enqueue(
        manga: Manga,
        chapters: List<Chapter>,
        settings: AiDownloadSettings,
        protectedMode: Boolean = false,
    ) {
        val downloadSettings = settings.forDownload()
        update { current ->
            val active = current.filter { it.state != AiTaskState.COMPLETE }.map { it.chapterId }.toSet()
            val batchId = current.firstOrNull { it.mangaId == manga.id && it.state != AiTaskState.COMPLETE }?.batchId
                ?: UUID.randomUUID().toString()
            val added = chapters.distinctBy { it.id }.filterNot { it.id in active }.map { chapter ->
                AiDownloadTask(
                    UUID.randomUUID().toString(),
                    manga.id,
                    chapter.id,
                    manga.title,
                    chapter.name,
                    downloadSettings,
                    batchId = batchId,
                    protectedMode = protectedMode,
                )
            }
            current.filterNot { task ->
                task.state == AiTaskState.COMPLETE &&
                    added.any { it.chapterId == task.chapterId }
            } +
                added
        }
        AiDownloadWorker.schedule(context)
    }

    internal fun setState(id: String, state: AiTaskState, error: String? = null) {
        update { tasks ->
            tasks.map { task ->
                if (task.id != id) {
                    task
                } else if (task.state == AiTaskState.COMPLETE && state == AiTaskState.QUEUED) {
                    task.copy(
                        id = UUID.randomUUID().toString(),
                        state = state,
                        settings = task.settings.forDownload().copy(reuse = false),
                        batchId = tasks.firstOrNull { it.mangaId == task.mangaId && it.state != AiTaskState.COMPLETE }
                            ?.batchId ?: UUID.randomUUID().toString(),
                        savedFiles = emptyList(),
                    )
                } else {
                    task.copy(state = state, error = error, revision = task.revision + 1, retryAt = null)
                }
            }
        }
        if (state == AiTaskState.QUEUED) AiDownloadWorker.schedule(context)
    }

    internal fun finish(
        task: AiDownloadTask,
        state: AiTaskState,
        error: String? = null,
        originalAvailable: Boolean? = null,
    ) {
        update { tasks ->
            tasks.map {
                if (it.hasRevision(task)) {
                    it.copy(
                        state = state,
                        error = error,
                        originalAvailable = originalAvailable,
                        retryAt = null,
                    )
                } else {
                    it
                }
            }
        }
    }

    internal fun rateLimited(task: AiDownloadTask, limit: DownloadSourceLimited, message: String?) {
        update { tasks ->
            if (tasks.none { it.hasRevision(task) }) return@update tasks
            tasks.map { current ->
                when {
                    limit.manualResume && current.mangaId == task.mangaId && current.protectedMode &&
                        current.state in setOf(AiTaskState.QUEUED, AiTaskState.WAITING)
                    -> current.copy(state = AiTaskState.PAUSED, retryAt = null, error = message)

                    current.hasRevision(task) ->
                        current.copy(state = AiTaskState.WAITING, retryAt = limit.retryAt, error = null)

                    else -> current
                }
            }
        }
    }

    @Synchronized
    internal fun recordPublishedFiles(task: AiDownloadTask, files: List<QueuedChapterFile>) {
        if (files.isEmpty()) return
        update { tasks ->
            tasks.map {
                if (it.hasRevision(task)) {
                    it.copy(savedFiles = (it.savedFiles + files).distinctBy { file -> file.uri })
                } else {
                    it
                }
            }
        }
    }

    internal fun moveUp(id: String) {
        update { tasks ->
            val index = tasks.indexOfFirst { it.id == id }
            if (index <= 0) tasks else tasks.toMutableList().apply { add(index - 1, removeAt(index)) }
        }
    }

    internal fun remove(id: String) {
        update { tasks -> tasks.filterNot { it.id == id } }
        AiDownloadWorker.schedule(context)
    }

    internal fun changeSeries(mangaId: Long, from: Set<AiTaskState>, to: AiTaskState) {
        update { tasks ->
            tasks.map { task ->
                if (task.mangaId == mangaId && task.state in from) {
                    task.copy(state = to, error = null, revision = task.revision + 1, retryAt = null)
                } else {
                    task
                }
            }
        }
        if (to == AiTaskState.QUEUED) AiDownloadWorker.schedule(context)
    }

    internal fun cancelSeries(mangaId: Long): List<QueuedChapterFile> {
        var files = emptyList<QueuedChapterFile>()
        update { tasks ->
            val current = currentAiBatch(tasks.filter { it.mangaId == mangaId })
                .takeIf { rows -> rows.any { it.state != AiTaskState.COMPLETE } }.orEmpty()
            files = current.flatMap { it.savedFiles }
            val ids = current.mapTo(HashSet()) { it.id }
            tasks.filterNot { it.id in ids }
        }
        AiDownloadWorker.schedule(context)
        return files
    }

    internal fun cancelPending(ids: Set<String>) {
        if (ids.isEmpty()) return
        update { tasks -> tasks.filterNot { it.id in ids && it.state != AiTaskState.COMPLETE } }
    }

    internal fun removeChapters(chapterIds: Set<Long>) = update { tasks ->
        tasks.filterNot { it.chapterId in chapterIds }
    }

    internal fun removeManga(mangaId: Long) = update { tasks -> tasks.filterNot { it.mangaId == mangaId } }

    @Synchronized
    internal fun <T> publishIfActive(task: AiDownloadTask, publish: () -> T): T? =
        if (task in tasks.value) publish() else null

    @Synchronized
    private fun update(transform: (List<AiDownloadTask>) -> List<AiDownloadTask>) {
        val updated = transform(mutableTasks.value)
        if (updated != mutableTasks.value) {
            check(store.edit().putString("tasks", json.encodeToString(updated)).commit()) { "Unable to save AI queue" }
            mutableTasks.value = updated
        }
    }
}

internal fun currentAiBatch(tasks: List<AiDownloadTask>): List<AiDownloadTask> {
    val active = tasks.filterNot { it.state == AiTaskState.COMPLETE }
    if (active.isEmpty()) return tasks
    val ids = active.mapNotNullTo(HashSet()) { it.batchId }
    return tasks.filter { it.state != AiTaskState.COMPLETE || it.batchId in ids }
}
