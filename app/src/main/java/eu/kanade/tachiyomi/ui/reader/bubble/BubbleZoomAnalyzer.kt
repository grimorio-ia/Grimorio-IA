package eu.kanade.tachiyomi.ui.reader.bubble

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.LruCache
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.upscale.RemoteAiServerDiscovery
import eu.kanade.tachiyomi.ui.reader.upscale.readerLocalGpuLock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okio.BufferedSource
import okio.buffer
import okio.source
import org.json.JSONObject
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal enum class BubbleBackend { LOCAL_GPU, COMPANION }

internal data class LoadedBubblePage(val bitmap: Bitmap, val fingerprint: String)

internal class BubbleZoomAnalyzer(
    private val app: Application,
    private val preferences: ReaderPreferences,
    network: NetworkHelper,
) {
    private val discovery = RemoteAiServerDiscovery(app, preferences, network)
    private val client = network.client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .callTimeout(25, TimeUnit.SECONDS)
        .build()
    private val detectionsByPage = LruCache<Triple<Long, BubbleBackend, String>, List<BubbleDetection>>(768)
    private val pageLock = Mutex()
    private val localExecutor = Executors.newSingleThreadExecutor()
    private val localDispatcher = localExecutor.asCoroutineDispatcher()
    private var localDetector: LocalBubbleDetector? = null
    private var localContour: MobileBubbleContour? = null
    private var closed = false

    fun hasLocalModel(): Boolean = LocalBubbleDetector.isAvailable(app)

    fun clearMemory() = detectionsByPage.evictAll()

    fun releaseLocalModel() {
        if (closed) return
        localExecutor.execute {
            val detector = localDetector
            localDetector = null
            val contour = localContour
            localContour = null
            try {
                contour.use { detector?.close() }
            } catch (error: Exception) {
                logcat(LogPriority.WARN, error) { "Unable to close Bubble Zoom GPU buffers" }
            }
        }
    }

    fun close() {
        if (closed) return
        releaseLocalModel()
        closed = true
        localDispatcher.close()
    }

    suspend fun loadPage(
        page: ReaderPage,
        transform: ((BufferedSource) -> BufferedSource)?,
    ): LoadedBubblePage = withContext(Dispatchers.IO) {
        val digest = MessageDigest.getInstance("SHA-256")
        val file = File.createTempFile("bubble-page-", ".image", app.cacheDir)
        try {
            page.openStream().source().buffer().use { source ->
                (transform?.invoke(source) ?: source).use { input ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        var size = 0L
                        while (true) {
                            ensureActive()
                            val count = input.read(buffer)
                            if (count < 0) break
                            size += count
                            if (size > MAX_PAGE_BYTES) throw IOException("Page exceeds the Bubble Zoom size limit")
                            digest.update(buffer, 0, count)
                            output.write(buffer, 0, count)
                        }
                    }
                }
            }
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) throw IOException("Could not read page image")
            val options = BitmapFactory.Options().apply {
                inSampleSize = sampleSize(bounds.outWidth, bounds.outHeight)
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bitmap =
                BitmapFactory.decodeFile(file.path, options) ?: throw IOException("Could not decode page image")
            val fingerprint = Base64.getUrlEncoder().withoutPadding().encodeToString(digest.digest())
            LoadedBubblePage(bitmap, fingerprint)
        } finally {
            file.delete()
        }
    }

    suspend fun analyze(
        page: ReaderPage,
        image: LoadedBubblePage,
        backend: BubbleBackend,
        cacheResult: Boolean = true,
    ): List<BubbleDetection> =
        pageLock.withLock {
            val key = Triple(page.chapter.chapter.id, backend, image.fingerprint)
            if (cacheResult) detectionsByPage.get(key)?.let { return@withLock it }
            val bitmap = image.bitmap
            val detections = when (backend) {
                BubbleBackend.LOCAL_GPU -> analyzePage(bitmap) { image ->
                    withContext(localDispatcher) {
                        readerLocalGpuLock.withLock {
                            val detector = localDetector ?: LocalBubbleDetector.open(app).also { localDetector = it }
                            detector.detect(image)
                        }
                    }
                }
                BubbleBackend.COMPANION -> withContext(Dispatchers.IO) {
                    val endpoint = discovery.resolveBaseUrl() ?: throw IOException("Companion was not found")
                    val url = "${endpoint.baseUrl}/api/bubble-zoom?include_candidates=1".toHttpUrlOrNull()
                        ?: throw IOException("Invalid Companion address")
                    val token = preferences.remoteAiToken.get().trim()
                    analyzePage(bitmap) { image ->
                        val upload = encodeForCompanion(image)
                        val request = Request.Builder().url(url)
                            .post(upload.toRequestBody("image/jpeg".toMediaType()))
                            .apply { if (token.isNotEmpty()) header("X-Reader-AI-Token", token) }
                            .build()
                        client.newCall(request).await().use { response ->
                            if (!response.isSuccessful) throw IOException("Companion HTTP ${response.code}")
                            val body = response.body
                            val source = body.source()
                            if (source.request(MAX_RESPONSE_BYTES + 1)) {
                                throw IOException("Companion response too large")
                            }
                            parseResponse(JSONObject(source.readUtf8()))
                        }
                    }
                }
            }
            if (cacheResult) detectionsByPage.put(key, detections)
            detections
        }

    suspend fun prepareContour(page: Bitmap, text: BubbleBox, backend: BubbleBackend): PreparedBubbleContour? =
        withContext(Dispatchers.Default) {
            if (!needsBubbleContour(page, text)) return@withContext null
            val search = contourSearch(text)
            val left = floor(search.left * page.width).toInt()
            val top = floor(search.top * page.height).toInt()
            val right = ceil(search.right * page.width).toInt()
            val bottom = ceil(search.bottom * page.height).toInt()
            val width = right - left
            val height = bottom - top
            val roi = BubbleBox.read(
                (text.left * page.width - left) / width,
                (text.top * page.height - top) / height,
                (text.right * page.width - left) / width,
                (text.bottom * page.height - top) / height,
            ) ?: return@withContext null
            val crop = Bitmap.createBitmap(page, left, top, width, height)
            val scale = minOf(1f, 640f / maxOf(width, height))
            val image = Bitmap.createScaledBitmap(
                crop,
                (width * scale).roundToInt().coerceAtLeast(1),
                (height * scale).roundToInt().coerceAtLeast(1),
                true,
            )
            try {
                val mask = when (backend) {
                    BubbleBackend.LOCAL_GPU -> withContext(localDispatcher) {
                        contourModelLock.withLock {
                            val model = localContour ?: MobileBubbleContour.open(app).also { localContour = it }
                            model.detect(image, roi)
                        }
                    }
                    BubbleBackend.COMPANION -> requestContour(image, roi)
                }
                mask?.takeIf { it.length <= MAX_CONTOUR_BYTES }?.let { PreparedBubbleContour(text, search, it) }
            } finally {
                if (image !== crop) image.recycle()
                if (crop !== page) crop.recycle()
            }
        }

    private suspend fun requestContour(image: Bitmap, text: BubbleBox): String? = withContext(Dispatchers.IO) {
        val endpoint = discovery.resolveBaseUrl() ?: throw IOException("Companion was not found")
        val url = "${endpoint.baseUrl}/api/bubble-contour".toHttpUrlOrNull()
            ?: throw IOException("Invalid Companion address")
        val token = preferences.remoteAiToken.get().trim()
        val request = Request.Builder().url(url)
            .post(encodeForCompanion(image).toRequestBody("image/jpeg".toMediaType()))
            .header("X-Bubble-Region", listOf(text.left, text.top, text.right, text.bottom).joinToString(","))
            .apply { if (token.isNotEmpty()) header("X-Reader-AI-Token", token) }
            .build()
        client.newCall(request).await().use { response ->
            if (!response.isSuccessful) throw IOException("Companion HTTP ${response.code}")
            val source = response.body.source()
            if (source.request(MAX_RESPONSE_BYTES + 1)) throw IOException("Contour response too large")
            val json = JSONObject(source.readUtf8())
            if (json.optInt("version") != 1) throw IOException("Unsupported contour response")
            if (json.isNull("mask")) null else json.getString("mask")
        }
    }

    private suspend fun analyzePage(
        bitmap: Bitmap,
        detect: suspend (Bitmap) -> List<BubbleDetection>,
    ): List<BubbleDetection> {
        val primary = buildList {
            for ((top, bottom) in tileBounds(bitmap.width, bitmap.height)) {
                val bounds = BubbleBox(0f, top.toFloat() / bitmap.height, 1f, bottom.toFloat() / bitmap.height)
                addAll(scan(bitmap, bounds, detect))
            }
        }
        val recovery = withContext(Dispatchers.Default) {
            BubbleRecovery.plan(primary, bitmap.width.toFloat() / bitmap.height) { hasBubbleOutline(bitmap, it) }
        } ?: return BubbleRecovery.accepted(primary)

        val secondary = try {
            scan(bitmap, recovery.window, detect)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Exception) {
            logcat(LogPriority.WARN, error) { "Unable to confirm Bubble Zoom candidates" }
            return BubbleRecovery.accepted(primary)
        }
        return BubbleRecovery.merge(primary, recovery, secondary)
    }

    private suspend fun scan(
        bitmap: Bitmap,
        bounds: BubbleBox,
        detect: suspend (Bitmap) -> List<BubbleDetection>,
    ): List<BubbleDetection> {
        currentCoroutineContext().ensureActive()
        val left = (bounds.left * bitmap.width).roundToInt().coerceIn(0, bitmap.width - 1)
        val top = (bounds.top * bitmap.height).roundToInt().coerceIn(0, bitmap.height - 1)
        val right = (bounds.right * bitmap.width).roundToInt().coerceIn(left + 1, bitmap.width)
        val bottom = (bounds.bottom * bitmap.height).roundToInt().coerceIn(top + 1, bitmap.height)
        val image = Bitmap.createBitmap(bitmap, left, top, right - left, bottom - top)
        return try {
            val x = left.toFloat() / bitmap.width
            val y = top.toFloat() / bitmap.height
            val sx = image.width.toFloat() / bitmap.width
            val sy = image.height.toFloat() / bitmap.height
            detect(image).mapNotNull { detection ->
                val box = detection.box
                BubbleBox.read(x + box.left * sx, y + box.top * sy, x + box.right * sx, y + box.bottom * sy)
                    ?.let { detection.copy(box = it) }
            }
        } finally {
            if (image !== bitmap) image.recycle()
        }
    }

    private fun encodeForCompanion(image: Bitmap): ByteArray {
        val factor = minOf(1f, 1536f / maxOf(image.width, image.height))
        val upload = Bitmap.createScaledBitmap(
            image,
            (image.width * factor).toInt().coerceAtLeast(1),
            (image.height * factor).toInt().coerceAtLeast(1),
            true,
        )
        return try {
            ByteArrayOutputStream().use { output ->
                check(upload.compress(Bitmap.CompressFormat.JPEG, 95, output)) { "Could not encode page" }
                output.toByteArray()
            }
        } finally {
            if (upload !== image) upload.recycle()
        }
    }

    private fun sampleSize(width: Int, height: Int): Int {
        var sample = 1
        while (
            (width.toLong() / sample) * (height.toLong() / sample) > 7_000_000L ||
            maxOf(width, height) / sample > 8192
        ) {
            sample *= 2
        }
        return sample
    }

    companion object {
        private val contourModelLock = Mutex()
        private const val MAX_PAGE_BYTES = 48L * 1024 * 1024
        private const val MAX_RESPONSE_BYTES = 64L * 1024

        internal fun tileBounds(width: Int, height: Int): List<Pair<Int, Int>> {
            if (height.toLong() <= width.toLong() * 2) return listOf(0 to height)
            val count = ceil(height / (width * 1.45)).toInt().coerceIn(2, 8)
            val step = height.toDouble() / count
            val overlap = (step * .12).toInt()
            return List(count) { index ->
                val top = ((index * step).toInt() - overlap).coerceAtLeast(0)
                val bottom = (((index + 1) * step).toInt() + overlap).coerceAtMost(height)
                top to bottom
            }
        }

        internal fun parseResponse(payload: JSONObject): List<BubbleDetection> {
            require(payload.getInt("version") == 1)
            val regions = payload.getJSONArray("regions")
            require(regions.length() <= 120)
            return buildList {
                for (index in 0 until regions.length()) {
                    val entry = regions.getJSONObject(index)
                    val kind = when (entry.getString("kind")) {
                        "panel" -> BubbleKind.PANEL
                        "text" -> BubbleKind.TEXT
                        else -> continue
                    }
                    val score = entry.getDouble("score").toFloat()
                    if (!score.isFinite() || score !in 0f..1f) continue
                    val box = entry.getJSONArray("box")
                    val region = BubbleBox.read(
                        box.getDouble(0).toFloat(),
                        box.getDouble(1).toFloat(),
                        box.getDouble(2).toFloat(),
                        box.getDouble(3).toFloat(),
                    ) ?: continue
                    add(BubbleDetection(kind, region, score))
                }
            }
        }
    }
}
