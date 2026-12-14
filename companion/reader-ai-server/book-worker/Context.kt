package dev.nooir.desktop.content

import dev.nooir.desktop.net.Uri
import java.io.File

internal class Context(val cacheDir: File) {
    val filesDir get() = cacheDir
    val contentResolver = ContentResolver()
}

internal class ContentResolver {
    fun openInputStream(uri: Uri) = uri.file.inputStream()
}
