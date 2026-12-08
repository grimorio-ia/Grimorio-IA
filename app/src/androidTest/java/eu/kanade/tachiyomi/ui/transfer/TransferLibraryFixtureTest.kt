package eu.kanade.tachiyomi.ui.transfer

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.runBlocking
import mihon.app.di.appGraph
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayOutputStream
import kotlin.time.Clock

@RunWith(AndroidJUnit4::class)
class TransferLibraryFixtureTest {
    @Test
    fun seedFavorites() = runBlocking {
        val graph = InstrumentationRegistry.getInstrumentation().targetContext.appGraph
        val favorites = graph.mangaRepository.insertNetworkManga(
            listOf(
                fixture("atlas", "Atlas of Tides", "Nina Vale"),
                fixture("celestial", "Celestial Map of the Cities Between the Stars", "Daniel Rocha"),
                fixture("garden", "Garden at Dusk", null),
            ),
        )
        for ((index, manga) in favorites.take(2).withIndex()) {
            val bitmap = Bitmap.createBitmap(200, 300, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(bitmap)
            canvas.drawColor(if (index == 0) Color.rgb(21, 93, 128) else Color.rgb(96, 46, 101))
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = if (index == 0) Color.rgb(182, 228, 227) else Color.rgb(248, 185, 139)
            }
            canvas.drawCircle(100f, 108f, 53f, paint)
            canvas.drawRect(38f, 190f, 162f, 196f, paint)
            canvas.drawRect(55f, 205f, 145f, 209f, paint)
            val bytes = ByteArrayOutputStream()
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, bytes)
            bytes.toByteArray().inputStream().use { graph.coverCache.setCustomCoverToCache(manga, it) }
            bitmap.recycle()
        }
        assertEquals(3, graph.mangaRepository.getFavorites().size)
    }

    private fun fixture(key: String, title: String, author: String?) = Manga.create().copy(
        source = 42,
        url = "transfer-library-fixture/$key",
        title = title,
        author = author,
        favoriteAt = Clock.System.now(),
        initialized = true,
    )
}
