package eu.kanade.tachiyomi.data.download.ai

import android.content.Context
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

    internal fun enqueue(manga: Manga, chapters: List<Chapter>, settings: AiDownloadSettings) {
        val downloadSettings = settings.forDownload()
        update { current ->
            val active = current.filter { it.state != AiTaskState.COMPLETE }.map { it.chapterId }.toSet()
            val added = chapters.distinctBy { it.id }.filterNot { it.id in active }.map { chapter ->
                AiDownloadTask(
                    UUID.randomUUID().toString(),
                    manga.id,
                    chapter.id,
                    manga.title,
                    chapter.name,
                    downloadSettings,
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
                    )
                } else {
                    task.copy(state = state, error = error, revision = task.revision + 1)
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
                if (it ==
                    task
                ) {
                    it.copy(state = state, error = error, originalAvailable = originalAvailable)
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
