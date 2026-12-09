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
        val buffer = ByteArrayOutputStream()
        ObjectOutputStream(buffer).use { it.writeObject(selection.screen()) }
        val restored = ObjectInputStream(ByteArrayInputStream(buffer.toByteArray())).use {
            it.readObject() as EreaderExportScreen
        }

        assertEquals(selection, restored.location)
    }
}
