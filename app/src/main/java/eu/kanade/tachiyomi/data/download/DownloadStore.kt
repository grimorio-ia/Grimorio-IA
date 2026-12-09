package eu.kanade.tachiyomi.data.download

import android.content.Context
import androidx.core.content.edit
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.model.Download
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager

/**
 * This class is used to persist active downloads across application restarts.
 */
@Inject
@SingleIn(AppScope::class)
class DownloadStore(
    context: Context,
    private val sourceManager: SourceManager,
    private val json: Json,
    private val getManga: GetManga,
    private val getChapter: GetChapter,
) {

    /**
     * Preference file where active downloads are stored.
     */
    private val preferences by lazy { context.getSharedPreferences("active_downloads", Context.MODE_PRIVATE) }
    private val seriesPrefs by lazy { context.getSharedPreferences("download_queue_series", Context.MODE_PRIVATE) }
    private val completed = MutableStateFlow(
        runCatching {
            json.decodeFromString<List<QueuedChapterFile>>(seriesPrefs.getString("completed", null) ?: "[]")
        }.getOrDefault(emptyList()).groupBy { it.mangaId },
    )
    internal val completedSeries = completed.asStateFlow()
    private val paused = MutableStateFlow(
        seriesPrefs.getStringSet("paused", emptySet()).orEmpty().mapNotNull(String::toLongOrNull).toSet(),
    )
    internal val pausedSeries = paused.asStateFlow()

    private val protectedPaused = MutableStateFlow(
        seriesPrefs.getStringSet("protected_paused", emptySet()).orEmpty().mapNotNull(String::toLongOrNull).toSet(),
    )
    internal val protectedPausedSeries = protectedPaused.asStateFlow()

    @Synchronized
    internal fun setProtectedPaused(mangaId: Long, value: Boolean) {
        val updated = if (value) protectedPaused.value + mangaId else protectedPaused.value - mangaId
        if (updated == protectedPaused.value) return
        seriesPrefs.edit { putStringSet("protected_paused", updated.map(Long::toString).toSet()) }
        protectedPaused.value = updated
    }

    @Synchronized
    internal fun recordCompleted(file: QueuedChapterFile) {
        val group = completed.value[file.mangaId].orEmpty().filterNot { it.chapterId == file.chapterId }
        saveCompleted(completed.value + (file.mangaId to (group + file)))
    }

    @Synchronized
    internal fun forgetSeries(mangaId: Long): List<QueuedChapterFile> {
        val files = completed.value[mangaId] ?: return emptyList()
        saveCompleted(completed.value - mangaId)
        return files
    }

    @Synchronized
    internal fun setPaused(mangaId: Long, value: Boolean) {
        val updated = if (value) paused.value + mangaId else paused.value - mangaId
        if (updated == paused.value) return
        seriesPrefs.edit { putStringSet("paused", updated.map(Long::toString).toSet()) }
        paused.value = updated
    }

    @Synchronized
    internal fun resetSeries() {
        seriesPrefs.edit { clear() }
        completed.value = emptyMap()
        paused.value = emptySet()
        protectedPaused.value = emptySet()
    }

    private fun saveCompleted(updated: Map<Long, List<QueuedChapterFile>>) {
        seriesPrefs.edit { putString("completed", json.encodeToString(updated.values.flatten())) }
        completed.value = updated
    }

    /**
     * Counter used to keep the queue order.
     */
    private var counter = 0

    /**
     * Adds a list of downloads to the store.
     *
     * @param downloads the list of downloads to add.
     */
    fun addAll(downloads: List<Download>) {
        preferences.edit {
            downloads.forEach { putString(getKey(it), serialize(it)) }
        }
    }

    /**
     * Removes a download from the store.
     *
     * @param download the download to remove.
     */
    fun remove(download: Download) {
        preferences.edit {
            remove(getKey(download))
        }
    }

    /**
     * Removes a list of downloads from the store.
     *
     * @param downloads the download to remove.
     */
    fun removeAll(downloads: List<Download>) {
        preferences.edit {
            downloads.forEach { remove(getKey(it)) }
        }
    }

    /**
     * Removes all the downloads from the store.
     */
    fun clear() {
        preferences.edit {
            clear()
        }
    }

    /**
     * Returns the preference's key for the given download.
     *
     * @param download the download.
     */
    private fun getKey(download: Download): String {
        return download.chapter.id.toString()
    }

    /**
     * Returns the list of downloads to restore. It should be called in a background thread.
     */
    suspend fun restore(): List<Download> {
        val objs = preferences.all
            .mapNotNull { it.value as? String }
            .mapNotNull { deserialize(it) }
            .sortedBy { it.order }

        val downloads = mutableListOf<Download>()
        if (objs.isNotEmpty()) {
            val cachedManga = mutableMapOf<Long, Manga?>()
            for ((mangaId, chapterId, _, protectedMode) in objs) {
                val manga = cachedManga.getOrPut(mangaId) {
                    getManga.await(mangaId)
                } ?: continue
                val source = sourceManager.get(manga.source) as? HttpSource ?: continue
                val chapter = getChapter.await(chapterId) ?: continue
                downloads.add(Download(source, manga, chapter, protectedMode))
            }
        }

        // Clear the store, downloads will be added again immediately.
        clear()
        return downloads
    }

    /**
     * Converts a download to a string.
     *
     * @param download the download to serialize.
     */
    private fun serialize(download: Download): String {
        val obj = DownloadObject(
            download.manga.id,
            download.chapter.id,
            counter++,
            download.protectedMode,
        )
        return json.encodeToString(obj)
    }

    /**
     * Restore a download from a string.
     *
     * @param string the download as string.
     */
    private fun deserialize(string: String): DownloadObject? {
        return try {
            json.decodeFromString<DownloadObject>(string)
        } catch (e: Exception) {
            null
        }
    }
}

/**
 * Class used for download serialization
 *
 * @param mangaId the id of the manga.
 * @param chapterId the id of the chapter.
 * @param order the order of the download in the queue.
 */
@Serializable
internal data class QueuedChapterFile(
    val mangaId: Long,
    val chapterId: Long,
    val uri: String,
    val modified: Long,
)

@Serializable
private data class DownloadObject(
    val mangaId: Long,
    val chapterId: Long,
    val order: Int,
    val protectedMode: Boolean = false,
)
