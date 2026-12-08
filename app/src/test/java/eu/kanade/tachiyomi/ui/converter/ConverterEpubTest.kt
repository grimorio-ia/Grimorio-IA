package eu.kanade.tachiyomi.ui.converter

import eu.kanade.tachiyomi.data.download.ai.AiOutput
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

class ConverterEpubTest {

    @TempDir
    lateinit var temp: File

    private val book = mapOf(
        "mimetype" to "application/epub+zip",
        "META-INF/container.xml" to "<container/>",
        "OEBPS/content.opf" to """<package version="3.0"><spine/></package>""",
        "OEBPS/nav.xhtml" to """<nav><a href="chapter.xhtml">Capítulo</a></nav>""",
        "OEBPS/chapter.xhtml" to """<p>Texto original</p><img src="art.JPG"/>""",
        "OEBPS/style.css" to "body { font-size: 1rem; }",
    )

    @Test
    fun preservesEpubEntriesAndReplacesOnlySupportedImages() = runBlocking {
        val images = mapOf("OEBPS/art.JPG" to "jpeg", "OEBPS/cover.png" to "png")
        val unchanged = book + ("OEBPS/illustration.svg" to "<svg/>")
        val original = writeBook(unchanged + images)
        val converted = File(temp, "converted.epub")
        val formats = mutableListOf<AiOutput>()
        upscaleEpub(original, converted, {}) { zip, entry, format, page, count ->
            formats += format
            assertEquals(2, count)
            File(temp, "new-$page").apply {
                val old = zip.getInputStream(entry).bufferedReader().use { it.readText() }
                writeText("$old improved")
            }
        }
        ZipFile(converted).use { zip ->
            val mimetype = zip.entries().nextElement()
            assertEquals("mimetype", mimetype.name)
            assertEquals(ZipEntry.STORED, mimetype.method)
            for ((name, originalBytes) in unchanged) {
                assertArrayEquals(
                    originalBytes.toByteArray(),
                    zip.getInputStream(zip.getEntry(name)).use {
                        it.readBytes()
                    },
                )
            }
            for ((name, image) in images) {
                assertArrayEquals(
                    "$image improved".toByteArray(),
                    zip.getInputStream(zip.getEntry(name)).use {
                        it.readBytes()
                    },
                )
            }
        }
        assertEquals(listOf(AiOutput.JPEG, AiOutput.PNG), formats)
    }

    @Test
    fun reportsWhenAnEpubContainsOnlyText() {
        val result = assertThrows(ConversionException::class.java) {
            runBlocking {
                upscaleEpub(writeBook(book), File(temp, "converted.epub"), {}) { _, _, _, _, _ ->
                    error("The image engine must not be called")
                }
            }
        }
        assertEquals(ConversionIssue.NO_IMAGES, result.issue)
    }

    private fun writeBook(entries: Map<String, String>): File = File(temp, "source.epub").apply {
        ZipOutputStream(outputStream()).use { output ->
            for ((name, value) in entries) {
                output.putNextEntry(ZipEntry(name))
                output.write(value.toByteArray())
                output.closeEntry()
            }
        }
    }
}
