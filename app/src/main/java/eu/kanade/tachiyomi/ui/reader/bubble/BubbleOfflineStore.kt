package eu.kanade.tachiyomi.ui.reader.bubble

import android.content.Context
import android.util.AtomicFile
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File

@Serializable
internal data class PreparedBubblePage(
    val fingerprint: String,
    val regions: List<BubbleDetection>,
    val contours: List<PreparedBubbleContour>? = null,
)

@Serializable
internal data class PreparedBubbleChapter(
    val version: Int,
    val revision: String,
    val pages: List<PreparedBubblePage>,
) {
    fun regions(index: Int, fingerprint: String): List<BubbleDetection>? =
        pages.getOrNull(index)?.takeIf { it.fingerprint == fingerprint }?.regions

    fun contours(index: Int, fingerprint: String): List<PreparedBubbleContour> =
        pages.getOrNull(index)?.takeIf { it.fingerprint == fingerprint }?.contours.orEmpty()
}

internal class BubbleOfflineStore(context: Context) {
    private val root = File(context.noBackupFilesDir, "bubble-zoom")

    fun read(chapterId: Long, enhanced: Boolean, revision: String): PreparedBubbleChapter? = synchronized(lock) {
        runCatching {
            val content = file(chapterId, enhanced).readFully().decodeToString()
            Json.decodeFromString<PreparedBubbleChapter>(content)
        }.getOrNull()?.takeIf { it.version == VERSION && it.revision == revision && it.pages.isNotEmpty() }
    }

    fun write(chapterId: Long, enhanced: Boolean, revision: String, pages: List<PreparedBubblePage>) {
        require(pages.isNotEmpty())
        val data = Json.encodeToString(PreparedBubbleChapter(VERSION, revision, pages)).encodeToByteArray()
        synchronized(lock) {
            val target = file(chapterId, enhanced)
            val stream = target.startWrite()
            try {
                stream.write(data)
                target.finishWrite(stream)
            } catch (error: Exception) {
                target.failWrite(stream)
                throw error
            }
        }
    }

    private fun file(chapterId: Long, enhanced: Boolean) = AtomicFile(File(root, "$chapterId-$enhanced.json"))

    private companion object {
        const val VERSION = 1
        val lock = Any()
    }
}
