package eu.kanade.tachiyomi.ui.converter

import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.pdf.PdfDocument
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ConverterAndroidSmokeTest {
    private val cache = InstrumentationRegistry.getInstrumentation().targetContext.cacheDir

    @Test
    fun rendersAllPdfPagesInOrder() = runBlocking {
        val pdf = File(cache, "converter-smoke.pdf")
        try {
            val document = PdfDocument()
            try {
                listOf(Color.BLUE, Color.RED).forEachIndexed { index, color ->
                    val page = document.startPage(PdfDocument.PageInfo.Builder(180, 240, index + 1).create())
                    page.canvas.drawColor(color)
                    document.finishPage(page)
                }
                pdf.outputStream().use(document::writeTo)
            } finally {
                document.close()
            }
            val seen = mutableListOf<Int>()
            forEachConverterPage(pdf, ConverterInputType.PDF, {}) { page, index, total ->
                assertEquals(2, total)
                assertEquals(seen.size + 1, index)
                val bitmap = checkNotNull(BitmapFactory.decodeByteArray(page, 0, page.size))
                try {
                    assertEquals(360, bitmap.width)
                    assertEquals(480, bitmap.height)
                    seen += bitmap.getPixel(180, 240)
                } finally {
                    bitmap.recycle()
                }
            }
            assertEquals(listOf(Color.BLUE, Color.RED), seen)
        } finally {
            pdf.delete()
        }
        Unit
    }

    @Test
    fun readsCbzImagesInNaturalOrder() = runBlocking {
        val cbz = File(cache, "converter-smoke.cbz")
        try {
            ZipOutputStream(cbz.outputStream()).use { zip ->
                listOf("10.png" to 10, "2.png" to 2, "1.png" to 1, "__MACOSX/0.png" to 0).forEach { (name, value) ->
                    zip.putNextEntry(ZipEntry(name))
                    zip.write(value)
                    zip.closeEntry()
                }
            }
            val seen = mutableListOf<Int>()
            forEachConverterPage(cbz, ConverterInputType.COMIC, {}) { page, index, total ->
                assertEquals(3, total)
                assertEquals(seen.size + 1, index)
                seen += page.single().toInt()
            }
            assertEquals(listOf(1, 2, 10), seen)
        } finally {
            cbz.delete()
        }
        Unit
    }
}
