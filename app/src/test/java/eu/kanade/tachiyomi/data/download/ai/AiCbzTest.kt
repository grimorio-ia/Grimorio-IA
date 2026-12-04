package eu.kanade.tachiyomi.data.download.ai

import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File
import java.util.concurrent.CancellationException
import java.util.zip.ZipFile

class AiCbzTest {
    @TempDir
    lateinit var workspace: File

    @Test
    fun `CBZ preserves ordered page bytes and metadata`() {
        val entries = fixtures()
        val result = File(workspace, "chapter.cbz")
        AiCbz.write(result, entries) {}
        AiCbz.validate(result, entries) {}
        ZipFile(result).use { zip ->
            assertEquals(entries.map { it.first }, zip.entries().toList().map { it.name })
            entries.forEach { (name, file) ->
                assertArrayEquals(file.readBytes(), zip.getInputStream(zip.getEntry(name)).use { it.readBytes() })
            }
        }
    }

    @Test
    fun `valid ZIP with altered or missing pages fails validation`() {
        val entries = fixtures()
        val result = File(workspace, "chapter.cbz")
        AiCbz.write(result, entries) {}
        entries.first().second.writeBytes(byteArrayOf(8, 2, 3))
        assertThrows(IllegalStateException::class.java) { AiCbz.validate(result, entries) {} }
        assertThrows(IllegalStateException::class.java) { AiCbz.validate(result, entries.drop(1)) {} }
        assertThrows(IllegalStateException::class.java) { AiCbz.validate(result, entries.reversed()) {} }
    }

    @Test
    fun `cancelling while copying a page prevents a valid archive`() {
        val entries = fixtures()
        val staging = File(workspace, "chapter.partial")
        var checks = 0
        assertThrows(CancellationException::class.java) {
            AiCbz.write(staging, entries) {
                if (++checks == 3) throw CancellationException()
            }
        }
        assertThrows(IllegalStateException::class.java) { AiCbz.validate(staging, entries) {} }
    }

    private fun fixtures() = listOf(
        "000001.png" to byteArrayOf(1, 2, 3),
        "000002.jpg" to byteArrayOf(4, 5, 6),
        "ComicInfo.xml" to "<ComicInfo><Title>Fixture</Title></ComicInfo>".toByteArray(),
    ).map { (name, bytes) -> name to File(workspace, name).apply { writeBytes(bytes) } }
}
