package eu.kanade.tachiyomi.ui.export

import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.GrayscalePng
import dev.nooir.bridge.NooirDeviceProfiles
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream

class EreaderExportProfilesTest {

    @Test
    fun bigmeProfilesKeepDistinctMonochromeAndColorResolutions() {
        val bw212 = NooirDeviceProfiles.forId("BIGME_B6_BW_212")
        val bw300 = NooirDeviceProfiles.forId("BIGME_B6_BW_300")
        val color = NooirDeviceProfiles.forId("BIGME_B6_COLOR")

        assertEquals(758 to 1024, bw212.width to bw212.height)
        assertEquals(1072 to 1448, bw300.width to bw300.height)
        assertTrue(bw300.grayscaleOnly)
        assertEquals(1072 to 1448, color.width to color.height)
        assertEquals(536 to 724, color.colorWidth to color.colorHeight)
        assertFalse(color.accepts(ExportFormat.XTC))
        assertEquals(ExportFormat.CBZ, ExportFormat.AUTO.resolved(color.id))
        assertEquals(2480, NooirDeviceProfiles.forId(NooirDeviceProfiles.custom(1860, 2480)).height)
    }

    @Test
    fun comicExportWritesOrderedGrayscalePages() {
        val png = GrayscalePng.encodeGray(2, 2, byteArrayOf(0, 64, 127, 255.toByte()))
        val book = ByteArrayOutputStream()
        val pages = sequenceOf(ArchivePage("Capítulo 1", png, 2, 2), ArchivePage("Capítulo 2", png, 2, 2))

        assertEquals(2, BookArchiveWriter.write(ExportFormat.CBZ, pages, book, ExtendedMetadata("Teste")))
        val pageEntries = ZipInputStream(ByteArrayInputStream(book.toByteArray())).use { zip ->
            generateSequence { zip.nextEntry }.map { it.name }.filter { it.endsWith(".png") }.toList()
        }
        assertEquals(2, pageEntries.size)
        assertEquals(pageEntries.sorted(), pageEntries)
    }
}
