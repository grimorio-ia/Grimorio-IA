package eu.kanade.tachiyomi.ui.export

import dev.nooir.bridge.ArchivePage
import dev.nooir.bridge.BookArchiveWriter
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.junit.jupiter.api.io.TempDir
import java.awt.image.BufferedImage
import java.awt.image.DataBufferByte
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FilterOutputStream
import java.io.IOException
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.Random
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile
import javax.imageio.ImageIO

class EreaderExportSaveTest {
    @TempDir
    lateinit var directory: File

    @Test
    fun `saves and rereads the complete EPUB`() {
        val source = fixture()
        val destination = destination()
        val progress = mutableListOf<ExportSaveProgress>()

        save(source, destination, onProgress = progress::add)

        assertArrayEquals(source.readBytes(), destination.readBytes())
        assertEquals(ExportSaveProgress(ExportSaveStage.VERIFYING, 100), progress.last())
        ZipFile(destination).use { assertTrue(it.getEntry("OEBPS/package.opf") != null) }
    }

    @Test
    fun `rejects an undersized destination before opening the book stream`() {
        val destination = destination()
        val bytes = 3_000_000_000L
        assertThrows(AndroidBookStorageFull::class.java) {
            saveVerifiedExport(
                source = { error("The source must not be opened") },
                expectedSize = bytes,
                expectedDigest = null,
                openDestination = destination::inputStream,
                writeDestination = { error("The destination must not be opened for writing") },
                removeDestination = destination::delete,
                checkActive = {},
                onProgress = {},
                destinationIsNew = true,
                checkDestinationSpace = {
                    assertEquals(bytes, it)
                    throw AndroidBookStorageFull()
                },
            )
        }
        assertFalse(destination.exists())
    }

    @Test
    fun `discards a copy that the provider silently truncates at close`() {
        val source = fixture()
        val destination = destination()
        assertThrows(IllegalStateException::class.java) {
            save(
                source,
                destination,
                write = {
                    object : FilterOutputStream(destination.outputStream()) {
                        override fun write(
                            bytes: ByteArray,
                            offset: Int,
                            length: Int,
                        ) = out.write(bytes, offset, length)
                        override fun close() {
                            super.close()
                            RandomAccessFile(destination, "rw").use { it.setLength(source.length() / 2) }
                        }
                    }
                },
            )
        }

        assertFalse(destination.exists())
        ZipFile(source).use { assertTrue(it.size() > 0) }
    }

    @Test
    fun `rejects same-size corruption even when the provider reports success`() {
        val source = fixture()
        val destination = destination()
        assertThrows(IllegalStateException::class.java) {
            save(
                source,
                destination,
                write = {
                    object : FilterOutputStream(destination.outputStream()) {
                        override fun write(
                            bytes: ByteArray,
                            offset: Int,
                            length: Int,
                        ) = out.write(bytes, offset, length)
                        override fun close() {
                            super.close()
                            RandomAccessFile(destination, "rw").use {
                                it.seek(64)
                                val original = it.read()
                                it.seek(64)
                                it.write(original xor 255)
                            }
                        }
                    }
                },
            )
        }

        assertFalse(destination.exists())
    }

    @Test
    fun `a write error removes the partial file`() {
        val source = fixture()
        val destination = destination()
        assertThrows(IOException::class.java) {
            save(
                source,
                destination,
                write = {
                    object : FilterOutputStream(destination.outputStream()) {
                        override fun write(bytes: ByteArray, offset: Int, length: Int) {
                            out.write(bytes, offset, length / 2)
                            throw IOException("Disk full")
                        }
                    }
                },
            )
        }

        assertFalse(destination.exists())
        assertTrue(source.exists())
    }

    @Test
    fun `cancelling either phase removes the new copy`() {
        val source = fixture()
        for (stage in ExportSaveStage.entries) {
            val destination = destination()
            var cancelled = false

            assertThrows(CancellationException::class.java) {
                save(
                    source,
                    destination,
                    onProgress = { if (it.stage == stage && it.percent > 0) cancelled = true },
                    checkActive = { if (cancelled) throw CancellationException() },
                )
            }

            assertFalse(destination.exists())
        }
        assertTrue(source.exists())
    }

    @Test
    fun `keeps the existing file if the picker returned a replacement target`() {
        val source = fixture()
        val destination = destination().apply { writeText("existing data") }

        assertThrows(ExportDestinationOccupied::class.java) { save(source, destination) }

        assertEquals("existing data", destination.readText())
    }

    @Test
    fun `failure verifying a new chapter leaves earlier verified chapters intact`() {
        val source = fixture()
        val first = File(directory, "01 - First.epub").apply { check(createNewFile()) }
        val second = File(directory, "02 - Second.epub").apply { check(createNewFile()) }
        save(source, first)
        var wrote = false

        assertThrows(IOException::class.java) {
            saveVerifiedExport(
                source = source,
                openDestination = {
                    assertTrue(wrote)
                    throw IOException("Could not reopen chapter")
                },
                writeDestination = {
                    wrote = true
                    second.outputStream()
                },
                removeDestination = second::delete,
                checkActive = {},
                onProgress = {},
                destinationIsNew = true,
            )
        }

        assertFalse(second.exists())
        assertArrayEquals(source.readBytes(), first.readBytes())
    }

    @Test
    fun `reports when the provider leaves an incomplete file`() {
        val source = fixture()
        val destination = destination()

        assertThrows(ExportPartialFileRemains::class.java) {
            saveVerifiedExport(
                source = source,
                openDestination = destination::inputStream,
                writeDestination = { throw IOException("Permission lost") },
                removeDestination = { false },
                checkActive = {},
                onProgress = {},
            )
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "GRIMORIO_LARGE_EXPORT_TEST", matches = "1")
    fun `saves a generated EPUB larger than two GiB`() {
        val source = fixture(pages = 850, side = 1024)
        val destination = destination()
        assertTrue(source.length() > 2L * 1024 * 1024 * 1024)

        save(source, destination)

        assertEquals(source.length(), destination.length())
        ZipFile(destination).use { zip ->
            assertTrue(zip.getEntry("OEBPS/package.opf") != null)
            assertTrue(zip.getEntry("OEBPS/images/p00850.png") != null)
        }
    }

    private fun fixture(pages: Int = 1, side: Int = 32): File {
        val image = BufferedImage(side, side, BufferedImage.TYPE_3BYTE_BGR)
        Random(29).nextBytes((image.raster.dataBuffer as DataBufferByte).data)
        val data = ByteArrayOutputStream().apply { check(ImageIO.write(image, "png", this)) }.toByteArray()
        val archivePage = ArchivePage("Test chapter", data, side, side)
        return File(directory, "prepared.epub").apply {
            outputStream().buffered().use {
                BookArchiveWriter.write(
                    ExportFormat.EPUB,
                    generateSequence { archivePage }.take(pages),
                    it,
                    ExtendedMetadata("Fixture"),
                )
            }
        }
    }

    private fun destination(): File = File(directory, "saved.epub").apply { check(createNewFile()) }

    private fun save(
        source: File,
        destination: File,
        write: () -> OutputStream = destination::outputStream,
        onProgress: (ExportSaveProgress) -> Unit = {},
        checkActive: () -> Unit = {},
    ) = saveVerifiedExport(
        source,
        destination::inputStream,
        write,
        destination::delete,
        checkActive,
        onProgress,
    )
}
