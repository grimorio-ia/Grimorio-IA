package eu.kanade.tachiyomi.ui.export

import android.app.Application
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ExportFormat
import dev.nooir.mangabridge.MangaConversionOptions
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.upscale.RemoteAiServerDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okio.BufferedSink
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.concurrent.TimeUnit

@Serializable
internal data class CompanionBook(
    val endpoint: String,
    val id: String,
    val key: String,
    val bytes: Long,
    val sha256: String,
    val skippedCrop: Boolean,
)

internal class CompanionBookUnavailable : IOException("Connect to a Companion that supports book processing")

internal class CompanionBookStorageFull : IOException("Insufficient disk space on the Companion PC")

internal class CompanionBookConnectionLost(cause: IOException) : IOException(
    "The connection to the Companion was interrupted",
    cause,
)

@Inject
@SingleIn(AppScope::class)
class CompanionBookClient(
    context: Context,
    private val preferences: ReaderPreferences,
    network: NetworkHelper,
) {
    private val app = context.applicationContext as Application
    private val resolver = app.contentResolver
    private val discovery = RemoteAiServerDiscovery(app, preferences, network)
    private val client = network.client.newBuilder()
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .callTimeout(0, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(90, TimeUnit.SECONDS)
        .build()
    private val random = SecureRandom()

    internal suspend fun export(
        book: ExportBook,
        profile: String?,
        format: ExportFormat,
        options: MangaConversionOptions,
        mode: EpubImageMode,
        imageFormat: ArchiveImageType?,
        onUpload: (Int, Int) -> Unit,
        onProgress: (Int, Int) -> Unit,
    ): CompanionBook = withContext(Dispatchers.IO) {
        val sources = mutableListOf<Uri>()
        val chapters = JSONArray()
        book.chapters.forEach { chapter ->
            val files = JSONArray()
            chapter.files.forEach { uri ->
                ensureActive()
                val name = if (uri.scheme == "file") {
                    uri.lastPathSegment
                } else {
                    resolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
                        if (it.moveToFirst()) it.getString(0) else null
                    } ?: uri.lastPathSegment
                }
                files.put(JSONObject().put("name", name ?: "page").put("slot", sources.size))
                sources += uri
            }
            chapters.put(JSONObject().put("title", chapter.title).put("enhanced", chapter.isAi).put("files", files))
        }
        val meta = book.metadata
        val metadata = JSONObject()
            .put("title", meta.title).put("author", meta.author).put("artist", meta.artist)
            .put("description", meta.description).put("genres", JSONArray(meta.genres))
            .put("publisher", meta.publisher).put("language", meta.language).put("series", meta.series)
            .put("identifier", meta.identifier).put("sourceUrl", meta.sourceUrl)
            .put("status", meta.status).put("rights", meta.rights)
        val manifest = JSONObject().put("kind", "export").put("format", format.name)
            .put("metadata", metadata).put("chapters", chapters).put("options", options.token())
            .put("profile", profile.orEmpty()).put("preserve", mode == EpubImageMode.PRESERVE)
            .put("imageFormat", imageFormat?.name.orEmpty())
        prepare(manifest, sources, onUpload, onProgress)
    }

    internal suspend fun convert(
        uri: Uri,
        title: String,
        type: String,
        format: ExportFormat,
        model: String,
        onProgress: (Int, Int) -> Unit,
    ): CompanionBook = withContext(Dispatchers.IO) {
        val manifest = JSONObject().put("kind", "convert").put("format", format.name)
            .put("metadata", JSONObject().put("title", title)).put("inputType", type).put("model", model)
        prepare(manifest, listOf(uri), { _, _ -> }, onProgress)
    }

    private suspend fun prepare(
        manifest: JSONObject,
        sources: List<Uri>,
        onUpload: (Int, Int) -> Unit,
        onProgress: (Int, Int) -> Unit,
    ): CompanionBook {
        val endpoint = discovery.resolveBaseUrl()?.baseUrl ?: throw CompanionBookUnavailable()
        val base = endpoint.trimEnd('/')
        val health = execute(Request.Builder().url("$base/health").build()) { body -> body.json() }
        if (!health.optBoolean("book_jobs")) throw CompanionBookUnavailable()
        val context = currentCoroutineContext()
        val sizes = sources.map { uri ->
            context.ensureActive()
            resolver.bookSourceSize(uri)
        }
        // Unknown sizes are checked individually when their streams are staged for upload.
        manifest.put("sourceBytes", sizes.sumOf { it.coerceAtLeast(0L) })
        manifest.optJSONArray("chapters")?.let { chapters ->
            var largestArchive = 0L
            for (index in 0 until chapters.length()) {
                val files = chapters.getJSONObject(index).getJSONArray("files")
                for (slot in 0 until files.length()) {
                    val file = files.getJSONObject(slot)
                    val name = file.getString("name")
                    if (name.endsWith(".cbz", true) || name.endsWith(".zip", true)) {
                        largestArchive = maxOf(largestArchive, sizes[file.getInt("slot")])
                    }
                }
            }
            manifest.put("scratchBytes", largestArchive)
        }
        val key = ByteArray(32).also(random::nextBytes).toHexString()
        val id = MessageDigest.getInstance("SHA-256").digest(key.encodeToByteArray()).toHexString().take(32)
        val job = CompanionBook(base, id, key, 0, "", false)
        var completed = false
        try {
            val created = execute(
                request(job, "/api/book-jobs").post(manifest.toString().toRequestBody(JSON)).build(),
            ) { body -> body.json() }
            check(created.getString("id") == id) { "Invalid Companion book identifier" }
            onUpload(0, sources.size)
            sources.forEachIndexed { index, uri ->
                upload(job, index, uri, sizes[index])
                onUpload(index + 1, sources.size)
            }
            controlRequest(request(job).url(jobUrl(job, "/run")).post(EMPTY).build())
            while (true) {
                val status = controlRequest(request(job).get().build())
                when (status.getString("state")) {
                    "ready" -> {
                        val bytes = status.getLong("size")
                        val sha256 = status.getString("sha256")
                        check(bytes > 0 && sha256.matches(Regex("[a-f0-9]{64}")))
                        completed = true
                        return job.copy(bytes = bytes, sha256 = sha256, skippedCrop = status.optBoolean("skippedCrop"))
                    }
                    "failed" -> {
                        if (status.optString("errorCode") == "insufficient_storage") throw CompanionBookStorageFull()
                        throw IOException(status.optString("error", "Companion book processing failed"))
                    }
                    else -> {
                        onProgress(status.optInt("current"), status.optInt("total"))
                        delay(1_000)
                    }
                }
            }
        } finally {
            if (!completed) release(job)
        }
    }

    private suspend fun upload(job: CompanionBook, index: Int, uri: Uri, size: Long) {
        val caller = currentCoroutineContext()
        val temporary = if (size <= 0) File.createTempFile("companion-input-", ".tmp", app.cacheDir) else null
        try {
            temporary?.let { file ->
                checkNotNull(resolver.openInputStream(uri)).use { input ->
                    file.outputStream().use { input.copyToChecked(it, caller::ensureActive, MAX_INPUT_BYTES) }
                }
            }
            val length = temporary?.length() ?: size
            check(length in 1..MAX_INPUT_BYTES) { "Invalid Companion input size" }
            val requestBody = object : RequestBody() {
                override fun contentType() = BYTES
                override fun contentLength() = length
                override fun writeTo(sink: BufferedSink) {
                    val stream = temporary?.inputStream() ?: checkNotNull(resolver.openInputStream(uri))
                    stream.use {
                        check(it.copyToChecked(sink.outputStream(), caller::ensureActive, length) == length) {
                            "Book input was truncated"
                        }
                    }
                }
            }
            val upload = request(job).url(jobUrl(job, "/inputs/$index")).post(requestBody).build()
            for (attempt in 0..2) {
                try {
                    execute(upload) { check(it.json().getLong("bytes") == length) }
                    break
                } catch (e: IOException) {
                    if (e is CompanionBookHttpError || e is CompanionBookStorageFull || attempt == 2) throw e
                    delay(1000L * (attempt + 1))
                }
            }
        } finally {
            temporary?.delete()
        }
    }

    internal suspend fun save(
        source: CompanionBook,
        destination: Uri,
        destinationIsNew: Boolean,
        onProgress: (ExportSaveProgress) -> Unit,
    ) {
        val caller = currentCoroutineContext()
        withContext(Dispatchers.IO + NonCancellable) {
            var response: Response? = null
            try {
                saveVerifiedExport(
                    source = {
                        val reply = client.newCall(request(source).url(jobUrl(source, "/output")).build()).execute()
                        response = reply
                        requireSuccessful(reply)
                        val body = checkNotNull(reply.body)
                        check(body.contentLength() == source.bytes) { "Unexpected Companion output size" }
                        body.byteStream()
                    },
                    expectedSize = source.bytes,
                    expectedDigest = source.sha256.hexToByteArray(),
                    openDestination = { checkNotNull(resolver.openInputStream(destination)) },
                    writeDestination = { checkNotNull(resolver.openOutputStream(destination, "w")) },
                    removeDestination = { DocumentsContract.deleteDocument(resolver, destination) },
                    checkActive = caller::ensureActive,
                    onProgress = onProgress,
                    destinationIsNew = destinationIsNew,
                    checkDestinationSpace = { resolver.requireBookDestinationSpace(destination, it) },
                )
            } finally {
                response?.close()
            }
        }
    }

    internal suspend fun stillReady(book: CompanionBook): Boolean = withContext(Dispatchers.IO) {
        try {
            execute(request(book).get().build()) { it.json().optString("state") == "ready" }
        } catch (e: CompanionBookHttpError) {
            if (e.status != 404 && e.status != 410) throw e
            false
        }
    }

    internal suspend fun release(book: CompanionBook) {
        withContext(Dispatchers.IO + NonCancellable) {
            runCatching {
                val call = client.newCall(request(book).delete().build())
                call.timeout().timeout(3, TimeUnit.SECONDS)
                call.execute().close()
            }
        }
    }

    private fun jobUrl(book: CompanionBook, path: String = "") =
        "${book.endpoint}/api/book-jobs/${book.id}$path".toHttpUrl()

    private fun request(book: CompanionBook, path: String? = null): Request.Builder = Request.Builder()
        .url(if (path == null) jobUrl(book) else "${book.endpoint}$path".toHttpUrl())
        .header("Connection", "close")
        .header("X-Reader-AI-Book-Key", book.key)
        .apply {
            preferences.remoteAiToken.get().trim().takeIf(String::isNotEmpty)?.let { header("X-Reader-AI-Token", it) }
        }

    private suspend fun controlRequest(request: Request): JSONObject {
        // Start is idempotent. Retrying it after a dropped acknowledgement keeps all uploaded files.
        for (attempt in 1..3) {
            try {
                return execute(request) { it.json() }
            } catch (error: IOException) {
                if (error is CompanionBookHttpError || error is CompanionBookStorageFull) throw error
                if (attempt == 3) throw CompanionBookConnectionLost(error)
                delay(700L * attempt)
            }
        }
        error("Unreachable")
    }

    private suspend fun <T> execute(request: Request, read: (Response) -> T): T =
        suspendCancellableCoroutine { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            continuation.resumeWith(
                runCatching {
                    call.execute().use { response ->
                        requireSuccessful(response)
                        read(response)
                    }
                },
            )
        }

    private fun requireSuccessful(response: Response) {
        if (response.code == 507) throw CompanionBookStorageFull()
        if (!response.isSuccessful) throw CompanionBookHttpError(response.code, response.body?.string().orEmpty())
    }

    private fun Response.json() = JSONObject(checkNotNull(body).string())

    private companion object {
        val JSON = "application/json".toMediaType()
        val BYTES = "application/octet-stream".toMediaType()
        val EMPTY = ByteArray(0).toRequestBody(null)
        const val MAX_INPUT_BYTES = 128L * 1024 * 1024 * 1024
    }
}

private class CompanionBookHttpError(val status: Int, message: String) : IOException("Companion HTTP $status. $message")
