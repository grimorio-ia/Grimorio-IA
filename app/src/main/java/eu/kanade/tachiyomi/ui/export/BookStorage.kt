package eu.kanade.tachiyomi.ui.export

import android.content.ContentResolver
import android.net.Uri
import android.os.StatFs
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import java.io.File
import java.io.IOException

internal class AndroidBookStorageFull(cause: Throwable? = null) : IOException("Insufficient storage on Android", cause)

internal fun ContentResolver.bookSourceSize(uri: Uri): Long =
    openAssetFileDescriptor(uri, "r")?.use { it.length } ?: -1L

internal fun requireBookWorkspaceSpace(workspace: File, required: Long) {
    if (required > 0 && StatFs(workspace.absolutePath).availableBytes < required) throw AndroidBookStorageFull()
}

internal fun ContentResolver.requireBookDestinationSpace(uri: Uri, required: Long) {
    if (required <= 0) return
    // Query the actual destination volume, including an SD card. Other providers may return a pipe or a proxy.
    val available = when {
        uri.scheme == ContentResolver.SCHEME_FILE -> {
            val parent = uri.path?.let { File(it).parent }
            parent?.let { runCatching { StatFs(it).availableBytes }.getOrNull() }
        }
        uri.authority in LOCAL_BOOK_DOCUMENT_PROVIDERS -> runCatching {
            openFileDescriptor(uri, "r")?.use { descriptor ->
                val fd = descriptor.fileDescriptor
                if (!OsConstants.S_ISREG(Os.fstat(fd).st_mode)) return@use null
                val disk = Os.fstatvfs(fd)
                disk.f_bavail * disk.f_frsize
            }
        }.getOrNull()
        else -> null
    }
    if (available != null && available < required) throw AndroidBookStorageFull()
}

internal fun Exception.asAndroidBookStorageFailure(): Exception {
    if (this is AndroidBookStorageFull || this is ExportPartialFileRemains) return this
    val diskFull = generateSequence<Throwable>(this) { it.cause }.take(12).any { cause ->
        (cause is ErrnoException && cause.errno in setOf(OsConstants.ENOSPC, OsConstants.EDQUOT)) ||
            cause.message?.contains("ENOSPC", ignoreCase = true) == true ||
            cause.message?.contains("EDQUOT", ignoreCase = true) == true ||
            cause.message?.contains("No space left on device", ignoreCase = true) == true
    }
    return if (diskFull) AndroidBookStorageFull(this) else this
}

private val LOCAL_BOOK_DOCUMENT_PROVIDERS = setOf(
    "com.android.externalstorage.documents",
    "com.android.providers.downloads.documents",
    "com.android.providers.media.documents",
)
