package eu.kanade.tachiyomi.ui.export

import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.ObjectInputStream
import java.io.ObjectOutputStream

class EreaderExportScreenStateTest {
    @Test
    fun `navigation can save and restore an export screen with a source selection`() {
        val selection = ExportScreenLocation(23, listOf(4, 5), ChapterExportSource.AI, nativeOnly = true)
        val restored = restore(EreaderExportScreen(23, listOf(4, 5), ChapterExportSource.AI, nativeOnly = true))

        assertEquals(selection, restored.location)
    }

    @Test
    fun `opening a ready file notification restores its position in the export queue`() {
        val restored = restore(ExportQueueScreen(requestedSave = 23))

        assertEquals(23, restored.requestedSave)
    }

    private inline fun <reified T> restore(screen: T): T {
        val buffer = ByteArrayOutputStream()
        ObjectOutputStream(buffer).use { it.writeObject(screen) }
        return ObjectInputStream(ByteArrayInputStream(buffer.toByteArray())).use { it.readObject() as T }
    }
}
