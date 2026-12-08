package dev.nooir.mangabridge

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.nooir.bridge.ArchiveImageType
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream

@RunWith(AndroidJUnit4::class)
class PreserveEpubImageSmokeTest {
    @Test
    fun cropRemovesWhiteMarginsAndRetainsPixelColors() {
        val png = samplePage()
        val page = preservedEpubPage("Chapter", { png.inputStream() }, true) {}
        assertEquals(72, page.width)
        assertEquals(60, page.height)
        assertEquals(ArchiveImageType.PNG, page.imageType)
        val cropped = checkNotNull(BitmapFactory.decodeByteArray(page.imagePng, 0, page.imagePng.size))
        try {
            assertEquals(Color.WHITE, cropped.getPixel(0, 0))
            assertEquals(Color.BLUE, cropped.getPixel(6, 6))
            assertEquals(Color.RED, cropped.getPixel(65, 53))
        } finally {
            cropped.recycle()
        }
    }

    @Test
    fun disablingCropKeepsEveryOriginalByte() {
        val png = samplePage()
        val page = preservedEpubPage("Chapter", { png.inputStream() }, false) {}
        assertEquals(100, page.width)
        assertEquals(80, page.height)
        assertArrayEquals(png, page.imagePng)
    }

    private fun samplePage(): ByteArray {
        val image = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(Color.WHITE)
            for (y in 16..63) {
                for (x in 20..79) image.setPixel(x, y, if (x < 50) Color.BLUE else Color.RED)
            }
            return ByteArrayOutputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            image.recycle()
        }
    }
}
