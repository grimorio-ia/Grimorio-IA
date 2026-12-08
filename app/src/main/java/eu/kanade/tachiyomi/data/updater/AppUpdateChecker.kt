package eu.kanade.tachiyomi.data.updater

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.core.content.pm.PackageInfoCompat
import dev.zacsweers.metro.AppScope
import dev.zacsweers.metro.Inject
import dev.zacsweers.metro.SingleIn
import eu.kanade.domain.base.BasePreferences
import eu.kanade.tachiyomi.BuildConfig
import eu.kanade.tachiyomi.data.download.ai.sha256
import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import eu.kanade.tachiyomi.util.system.isNightlyBuildType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.security.MessageDigest

enum class AppUpdateChannel {
    Stable,
    Nightly,
}

data class AppUpdate(
    val tag: String,
    val info: String,
    val fileName: String,
    val sha256: String,
    val size: Long,
    val versionCode: Int,
) : java.io.Serializable {
    val releaseLink: String get() = "$REPOSITORY_WEB/releases/tag/$tag"
    val downloadLink: String get() = "$REPOSITORY_WEB/releases/download/$tag/$fileName"
}

@Inject
@SingleIn(AppScope::class)
class AppUpdateChecker(
    private val context: Context,
    private val preferences: BasePreferences,
) {
    private val client = OkHttpClient.Builder().followSslRedirects(false).build()

    suspend fun checkForUpdate(): AppUpdate? = withContext(Dispatchers.IO) {
        val channel = preferences.appUpdateChannel.get()
        val path = if (channel == AppUpdateChannel.Stable) "releases/latest" else "releases?per_page=30"
        val request = Request.Builder()
            .url("https://api.github.com/repos/grimorio-ia/Grimorio-IA/$path")
            .header("Accept", "application/vnd.github+json")
            .header("X-GitHub-Api-Version", "2022-11-28")
            .cacheControl(CacheControl.FORCE_NETWORK)
            .build()
        val found = client.newCall(request).await().use { response ->
            if (response.code == 404 && channel == AppUpdateChannel.Stable) return@use null
            if (!response.isSuccessful) throw IOException("GitHub update check failed (${response.code})")
            parseAppUpdate(response.body.string(), channel, BuildConfig.VERSION_CODE)
        }
        found.takeIf { channel == preferences.appUpdateChannel.get() }
    }

    suspend fun download(update: AppUpdate, file: File, progress: ProgressListener) = withContext(Dispatchers.IO) {
        val request = Request.Builder().url(update.downloadLink).build()
        try {
            client.newCachelessCallWithProgress(request, progress).await().use { response ->
                if (!response.isSuccessful) throw IOException("GitHub APK download failed (${response.code})")
                var total = 0L
                response.body.byteStream().use { source ->
                    file.outputStream().buffered().use { output ->
                        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
                        while (true) {
                            ensureActive()
                            val count = source.read(buffer)
                            if (count < 0) break
                            total += count
                            check(total <= update.size) { "Invalid APK size" }
                            output.write(buffer, 0, count)
                        }
                    }
                }
                check(total == update.size) { "Incomplete APK download" }
            }
            check(file.inputStream().use { it.sha256 { ensureActive() } } == update.sha256) {
                "Invalid APK digest"
            }
            verifyPackage(file, update)
        } catch (e: Exception) {
            file.delete()
            throw e
        }
    }

    @Suppress("DEPRECATION")
    private fun verifyPackage(file: File, update: AppUpdate) {
        val modernSigning = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
        val flags = if (modernSigning) PackageManager.GET_SIGNING_CERTIFICATES else PackageManager.GET_SIGNATURES
        val info = checkNotNull(context.packageManager.getPackageArchiveInfo(file.path, flags)) {
            "GitHub did not return a readable APK"
        }
        check(
            info.packageName == context.packageName &&
                PackageInfoCompat.getLongVersionCode(info) == update.versionCode.toLong() &&
                update.versionCode > BuildConfig.VERSION_CODE,
        ) { "The APK does not match the installed app or the selected release" }
        val signers = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            info.signingInfo?.apkContentsSigners
        } else {
            info.signatures
        }
        val signature = checkNotNull(signers?.singleOrNull()) { "Missing Grimório IA signing certificate" }
        val digest = MessageDigest.getInstance("SHA-256").digest(signature.toByteArray()).toHexString()
        check(digest == SIGNING_CERT_SHA256) { "Unexpected Grimório IA signing certificate" }
    }
}

internal fun parseAppUpdate(json: String, channel: AppUpdateChannel, installedVersionCode: Int): AppUpdate? {
    val releases = if (channel == AppUpdateChannel.Stable) {
        listOf(releaseJson.decodeFromString<UpdateRelease>(json))
    } else {
        releaseJson.decodeFromString<List<UpdateRelease>>(json)
    }
    return releases.asSequence()
        .mapNotNull { release ->
            val tag = release.tag
            val nightly = channel == AppUpdateChannel.Nightly
            if (release.draft || release.prerelease != nightly) return@mapNotNull null
            if (!(if (nightly) NIGHTLY_TAG else STABLE_TAG).matches(tag)) return@mapNotNull null
            val expectedName = "Grimorio-IA-${tag.removePrefix("v")}-arm64.apk"
            val asset = release.assets.singleOrNull { it.name == expectedName && it.state == "uploaded" }
                ?: return@mapNotNull null
            val versionCode = asset.label?.takeIf { it.startsWith("android-version-code:") }
                ?.substringAfter(':')?.toIntOrNull() ?: return@mapNotNull null
            val digest = asset.digest.orEmpty()
            if (versionCode <= installedVersionCode || !DIGEST.matches(digest) || asset.size <= 0) {
                return@mapNotNull null
            }
            AppUpdate(tag, release.body.orEmpty(), expectedName, digest.substringAfter(':'), asset.size, versionCode)
        }
        .maxByOrNull { it.versionCode }
}

@Serializable
private data class UpdateRelease(
    @SerialName("tag_name") val tag: String,
    val draft: Boolean,
    val prerelease: Boolean,
    val body: String? = null,
    val assets: List<UpdateAsset> = emptyList(),
)

@Serializable
private data class UpdateAsset(
    val name: String,
    val state: String,
    val label: String? = null,
    val digest: String? = null,
    val size: Long,
)

private val releaseJson = Json { ignoreUnknownKeys = true }
private val STABLE_TAG = Regex("""v\d+\.\d+\.\d+""")
private val NIGHTLY_TAG = Regex("""nightly-\d+""")
private val DIGEST = Regex("""sha256:[0-9a-f]{64}""")
private const val SIGNING_CERT_SHA256 = "8638a5b26be147b1fbe160e176b267205d01036c1c871d3d6f25e0be789803ec"

const val REPOSITORY_WEB = "https://github.com/grimorio-ia/Grimorio-IA"

val RELEASE_URL: String
    get() = if (isNightlyBuildType || BuildConfig.APP_RELEASE_CHANNEL == "Nightly") {
        "$REPOSITORY_WEB/releases"
    } else {
        "$REPOSITORY_WEB/releases/tag/v${BuildConfig.VERSION_NAME}"
    }
