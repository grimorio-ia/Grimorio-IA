package eu.kanade.tachiyomi.ui.export

import dev.nooir.bridge.ExportFormat
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class PendingEreaderExportsTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `keeps each ready export across cache cleanup and recreation`() {
        val cache = File(directory, "cache")
        val durable = File(directory, "pending")
        val first = fixture(cache, 1)
        val second = fixture(cache, 2)
        val store = PendingEreaderExports(durable)
        val kept = listOf(store.keep(second), store.keep(first))
        cache.deleteRecursively()

        assertEquals(kept, PendingEreaderExports(durable).load())
        assertEquals(listOf("Result 2", "Result 1"), kept.map { checkNotNull(it.result).file.readText() })

        store.remove(kept.last())
        assertFalse(checkNotNull(kept.last().result).file.exists())
        assertEquals(listOf(kept.first()), PendingEreaderExports(durable).load())
    }

    @Test
    fun `ignores a ready entry whose file was truncated`() {
        val store = PendingEreaderExports(File(directory, "pending"))
        val export = store.keep(fixture(File(directory, "cache"), 1))
        checkNotNull(export.result).file.writeText("x")
        assertEquals(emptyList<PendingEreaderExport>(), store.load())
    }

    private fun fixture(cache: File, session: Int): PendingEreaderExport {
        val workspace = File(cache, session.toString()).apply { mkdirs() }
        val file = File(workspace, "Book.epub").apply { writeText("Result " + session) }
        return PendingEreaderExport(
            session,
            ExportScreenLocation(1, listOf(2, 3), ChapterExportSource.ORIGINAL, nativeOnly = false),
            EreaderExportResult(file, skippedMarginCrop = session == 1),
            ExportFormat.EPUB,
        )
    }
}
