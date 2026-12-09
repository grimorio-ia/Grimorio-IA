package eu.kanade.tachiyomi.ui.export

import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.GrayscalePng
import dev.nooir.bridge.NooirDeviceProfiles
import dev.nooir.bridge.PageRegion
import dev.nooir.bridge.PanelWhitespaceCrop
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.awt.image.BufferedImage
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipInputStream
import javax.imageio.ImageIO

class EreaderExportProfilesTest {

    @Test
    fun landscapeEpubRetainsImageBytesAndWritesOrientationForBothFormats() {
        val png = GrayscalePng.encodeGray(2, 3, byteArrayOf(0, 64, 127, 0, 0, 0))
        val page = ArchivePage("Capítulo", png, 2, 3)
        for (format in listOf(ExportFormat.EPUB, ExportFormat.EPUB2)) {
            val book = ByteArrayOutputStream()
            BookArchiveWriter.write(format, sequenceOf(page), book, ExtendedMetadata("Série", epubLandscape = true))
            val entries = ZipInputStream(ByteArrayInputStream(book.toByteArray())).use { zip ->
                generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
            }
            assertArrayEquals(png, entries.getValue("OEBPS/images/p00001.png"))
            val opf = entries.getValue("OEBPS/package.opf").decodeToString()
            when (format) {
                ExportFormat.EPUB -> {
                    assertTrue(opf.contains("property=\"rendition:orientation\">landscape</meta>"))
                    assertTrue(
                        entries.getValue("OEBPS/text/p00001.xhtml").decodeToString().contains("width=2,height=3"),
                    )
                }
                else -> assertTrue(opf.contains("""name="orientation-lock" content="landscape""""))
            }
        }
    }

    @Test
    fun bothEpubVersionsReferenceEachPageUsingItsEncodedImageFormat() {
        val jpg = ByteArrayOutputStream().apply {
            check(ImageIO.write(BufferedImage(12, 8, BufferedImage.TYPE_INT_RGB), "jpg", this))
        }.toByteArray()
        val png = GrayscalePng.encodeGray(2, 3, byteArrayOf(0, 64, 127, 0, 0, 0))
        val pages = listOf(
            ArchivePage("Chapter 1", jpg, 12, 8, imageType = ArchiveImageType.JPEG),
            ArchivePage("Chapter 2", png, 2, 3),
        )

        for (format in listOf(ExportFormat.EPUB, ExportFormat.EPUB2)) {
            val book = ByteArrayOutputStream()
            assertEquals(2, BookArchiveWriter.write(format, pages.asSequence(), book, ExtendedMetadata("Test book")))
            val entries = ZipInputStream(book.toByteArray().inputStream()).use { zip ->
                generateSequence { zip.nextEntry }.associate { it.name to zip.readBytes() }
            }
            assertArrayEquals(jpg, entries.getValue("OEBPS/images/p00001.jpg"))
            assertArrayEquals(png, entries.getValue("OEBPS/images/p00002.png"))
            val opf = entries.getValue("OEBPS/package.opf").decodeToString()
            assertTrue(opf.contains("images/p00001.jpg\" media-type=\"image/jpeg\""))
            assertTrue(opf.contains("images/p00002.png\" media-type=\"image/png\""))
            assertTrue(entries.getValue("OEBPS/text/p00001.xhtml").decodeToString().contains("../images/p00001.jpg"))
            assertTrue(entries.getValue("OEBPS/text/p00002.xhtml").decodeToString().contains("../images/p00002.png"))
        }
    }

    @Test
    fun whiteMarginsAreRemovedWithoutDroppingInkAlongTheEdges() {
        val page = PageRegion(0, 0, 100, 80)
        assertEquals(
            PageRegion(14, 10, 86, 70),
            PanelWhitespaceCrop.trim(page) { x, y ->
                x in 20..79 && y in 16..63
            },
        )
        assertEquals(
            page,
            PanelWhitespaceCrop.trim(page) { x, y ->
                (x in 20..79 && y in 16..63) || (x == 1 && y == 9)
            },
        )
    }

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
