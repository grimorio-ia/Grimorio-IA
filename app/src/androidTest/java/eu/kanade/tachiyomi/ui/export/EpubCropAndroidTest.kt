package eu.kanade.tachiyomi.ui.export

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.mangabridge.MangaConversionOptions
import eu.kanade.tachiyomi.data.coil.MangaImageDecoding
import eu.kanade.tachiyomi.data.download.ai.AiCbz
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.File
import java.util.UUID
import java.util.zip.CRC32
import java.util.zip.DeflaterOutputStream
import java.util.zip.ZipFile

@RunWith(AndroidJUnit4::class)
class EpubCropAndroidTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val cropOptions = MangaConversionOptions(cropWhiteMargins = true)

    @Test
    fun exportsNativeFourTimesPagesAndKeepsOversizedPagesIntact() = runBlocking {
        val work = File(context.cacheDir, "epub-crop-test-${UUID.randomUUID()}").apply { check(mkdir()) }
        try {
            val large = File(work, "large.png")
            writeMangaSizedPage(large)
            val oversized = File(work, "oversized.png")
            writeWhitePng(oversized, 8000, 8000)

            val archive = File(work, "enhanced.cbz")
            AiCbz.write(archive, listOf("000001.png" to large, "000002.png" to oversized)) {}
            val book = ExportBook(
                metadata = ExtendedMetadata("EPUB crop regression"),
                chapters = listOf(ExportChapter("Chapter 1", listOf(Uri.fromFile(archive)), isAi = true)),
            )
            val preview = previewEreaderExport(context, book, null, ExportFormat.EPUB, cropOptions, EpubImageMode.PRESERVE)
            try {
                assertFalse(preview.skippedMarginCrop)
                assertTrue(preview.image.width > 0)
            } finally {
                preview.image.recycle()
            }
            for (format in listOf(ExportFormat.EPUB, ExportFormat.EPUB2)) {
                val result = createEreaderExport(context, book, null, format, cropOptions, EpubImageMode.PRESERVE) { _, _ -> }
                try {
                    assertTrue(result.skippedMarginCrop)
                    ZipFile(result.file).use { zip ->
                        val png = zip.entries().asSequence().filter { it.name.endsWith(".png") }.toList()
                        assertEquals(2, png.size)
                        val cropped = MangaImageDecoding.decode(open = { zip.getInputStream(png[0]) })!!
                        try {
                            assertTrue(cropped.width in 4100 until 4496)
                            assertTrue(cropped.height in 5900 until 6400)
                            assertEquals(Color.rgb(32, 77, 134), cropped.getPixel(cropped.width / 2, cropped.height / 2))
                        } finally {
                            cropped.recycle()
                        }
                        assertArrayEquals(oversized.readBytes(), zip.getInputStream(png[1]).use { it.readBytes() })
                    }
                } finally {
                    result.file.parentFile?.deleteRecursively()
                }
            }
        } finally {
            work.deleteRecursively()
        }
        Unit
    }

    private fun writeMangaSizedPage(destination: File) {
        val bitmap = Bitmap.createBitmap(4496, 6400, Bitmap.Config.ARGB_8888)
        try {
            val canvas = Canvas(bitmap)
            canvas.drawColor(Color.WHITE)
            val paint = Paint().apply { color = Color.rgb(32, 77, 134) }
            canvas.drawRect(185f, 220f, 4300f, 6150f, paint)
            destination.outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally {
            bitmap.recycle()
        }
    }

    private fun writeWhitePng(destination: File, width: Int, height: Int) {
        val compressed = ByteArrayOutputStream()
        val row = ByteArray(width * 3 + 1) { 255.toByte() }.apply { this[0] = 0 }
        DeflaterOutputStream(compressed).use { output -> repeat(height) { output.write(row) } }
        DataOutputStream(destination.outputStream()).use { output ->
            output.writeLong(0x89504E470D0A1A0AUL.toLong())
            val header = ByteArrayOutputStream().also { bytes ->
                DataOutputStream(bytes).use {
                    it.writeInt(width)
                    it.writeInt(height)
                    it.write(byteArrayOf(8, 2, 0, 0, 0))
                }
            }
            chunk(output, "IHDR", header.toByteArray())
            chunk(output, "IDAT", compressed.toByteArray())
            chunk(output, "IEND", byteArrayOf())
        }
    }

    private fun chunk(output: DataOutputStream, name: String, data: ByteArray) {
        val type = name.toByteArray(Charsets.US_ASCII)
        val crc = CRC32().apply {
            update(type)
            update(data)
        }
        output.writeInt(data.size)
        output.write(type)
        output.write(data)
        output.writeInt(crc.value.toInt())
    }
}
