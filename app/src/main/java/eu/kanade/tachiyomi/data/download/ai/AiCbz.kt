package eu.kanade.tachiyomi.data.download.ai

import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

internal object AiCbz {
    const val SETTINGS_ENTRY = "MihonAI.json"

    fun write(output: File, entries: List<Pair<String, File>>, checkActive: () -> Unit) {
        require(entries.map { it.first }.distinct().size == entries.size)
        ZipOutputStream(output.outputStream().buffered()).use { zip ->
            zip.setLevel(0)
            entries.forEach { (name, file) ->
                checkActive()
                zip.putNextEntry(ZipEntry(name))
                file.inputStream().use { it.copyToChecked(zip, checkActive) }
                zip.closeEntry()
            }
        }
    }

    fun validate(file: File, entries: List<Pair<String, File>>, checkActive: () -> Unit) {
        ZipFile(file).use { zip ->
            val actual = zip.entries().toList()
            check(actual.map { it.name } == entries.map { it.first }) { "Invalid CBZ page order" }
            actual.zip(entries).forEach { (entry, expected) ->
                check(!entry.isDirectory && entry.size == expected.second.length()) { "Incomplete CBZ entry" }
                val archived = zip.getInputStream(entry).use { it.sha256(checkActive) }
                val original = expected.second.inputStream().use { it.sha256(checkActive) }
                check(archived == original) { "CBZ entry failed integrity validation" }
            }
        }
    }
}

internal fun InputStream.copyToChecked(
    output: OutputStream,
    checkActive: () -> Unit,
    limit: Long = Long.MAX_VALUE,
    onProgress: ((Long) -> Unit)? = null,
): Long {
    val buffer = ByteArray(64 * 1024)
    var total = 0L
    while (true) {
        checkActive()
        val count = read(buffer)
        if (count == -1) return total
        total += count
        check(total <= limit) { "Input exceeds the size limit" }
        output.write(buffer, 0, count)
        onProgress?.invoke(total)
    }
}

internal fun InputStream.sha256(checkActive: () -> Unit = {}): String {
    val digest = MessageDigest.getInstance("SHA-256")
    copyToChecked(
        object : OutputStream() {
            override fun write(value: Int) = digest.update(value.toByte())
            override fun write(bytes: ByteArray, offset: Int, length: Int) = digest.update(bytes, offset, length)
        },
        checkActive,
    )
    return digest.digest().joinToString("") { "%02x".format(it) }
}
