package eu.kanade.tachiyomi.data.download.ai

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.source.Source
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertSame
import org.junit.jupiter.api.Test

class AiDownloadStorageTest {
    @Test
    fun `old and current directory names resolve the newest completed CBZ`() = runBlocking {
        val provider = mockk<DownloadProvider>()
        val source = mockk<Source>()
        val manga = mockk<UniFile>()
        val root = mockk<UniFile>()
        val legacy = mockk<UniFile>()
        val current = mockk<UniFile>()
        val original = mockk<UniFile>()
        val oldCbz = file("0000000000000001-abcd.cbz")
        val newCbz = file("0000000000000002-abcd.cbz")
        val incomplete = file("0000000000000003-abcd.cbz.partial")

        coEvery { provider.findMangaDir("Title", source) } returns manga
        every { manga.findFile(AI_DOWNLOAD_DIRECTORY) } returns root
        every { provider.getValidChapterDirNames("Chapter", null, "/chapter") } returns
            listOf("new-name", "old-name", "new-name", "original.cbz")
        every { root.findFile("new-name") } returns current
        every { root.findFile("old-name") } returns legacy
        every { root.findFile("original.cbz") } returns original
        every { original.isDirectory } returns false
        every { current.isDirectory } returns true
        every { legacy.isDirectory } returns true
        every { current.listFiles() } returns arrayOf(oldCbz)
        every { legacy.listFiles() } returns arrayOf(incomplete, newCbz)

        assertEquals(
            listOf(current, legacy),
            provider.aiChapterDirectories("Title", "Chapter", null, "/chapter", source),
        )
        assertSame(newCbz, provider.findAiArchive("Title", "Chapter", null, "/chapter", source))
    }

    private fun file(fileName: String): UniFile = mockk {
        every { isFile } returns true
        every { name } returns fileName
    }
}
