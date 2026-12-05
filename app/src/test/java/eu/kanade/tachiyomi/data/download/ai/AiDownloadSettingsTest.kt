package eu.kanade.tachiyomi.data.download.ai

import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertFalse
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test

class AiDownloadSettingsTest {
    @Test
    fun `older remote downloads use the standard delivery mode`() {
        val stored = """{"remote":true,"model":"DETAILED","width":0,"wholeChapter":true}"""

        val settings = Json.decodeFromString<AiDownloadSettings>(stored)

        assertFalse(settings.receiveWhileProcessing)
        assertTrue(settings.wholeChapter)
        val optedIn = settings.copy(receiveWhileProcessing = true)
        assertEquals(optedIn, Json.decodeFromString<AiDownloadSettings>(Json.encodeToString(optedIn)))
    }

    @Test
    fun `an archive created with bundled bubble preparation is still readable`() {
        val stored = """
            {
                "settings": {
                    "remote": true,
                    "model": "DETAILED",
                    "width": 0,
                    "prepareBubbles": true,
                    "prepareBubbleContours": true,
                    "receiveWhileProcessing": true
                },
                "pipeline": "test",
                "pageCount": 12
            }
        """.trimIndent()

        val archive = Json.decodeFromString<AiArchiveMetadata>(stored)

        assertEquals(12, archive.pageCount)
        assertTrue(archive.settings.receiveWhileProcessing)
        assertEquals(4, archive.settings.scale)
    }

    @Test
    fun `existing local tasks retain 2x JPEG`() {
        val stored = """{"remote":false,"model":"FAST","width":0}"""

        val settings = Json.decodeFromString<AiDownloadSettings>(stored)

        assertEquals(LocalAiScale.X2, settings.localScale)
        assertEquals(2, settings.scale)
        assertEquals(AiOutput.JPEG, settings.output)
    }

    @Test
    fun `an existing local 4x PNG record is readable and downloads in 2x`() {
        val stored = """{"remote":false,"model":"FAST","width":0,"output":"PNG","localScale":"X4"}"""
        val restored = Json.decodeFromString<AiDownloadSettings>(stored)
        val download = restored.forDownload()

        assertEquals(4, restored.scale)
        assertEquals(2, download.scale)
        assertEquals("png", download.output.extension)
    }

    @Test
    fun `remote jobs retain the Companion scale and supported formats`() {
        val settings = AiDownloadSettings(
            remote = true,
            model = ReaderPreferences.RemoteAiModel.DETAILED,
            width = 1072,
            localScale = LocalAiScale.X4,
            output = AiOutput.WEBP,
        )

        assertEquals(4, settings.scale)
        assertEquals(settings, settings.forDownload())
        assertEquals(listOf(AiOutput.JPEG, AiOutput.PNG), AiOutput.localFormats)
        assertEquals(AiOutput.WEBP, settings.output)
    }
}
