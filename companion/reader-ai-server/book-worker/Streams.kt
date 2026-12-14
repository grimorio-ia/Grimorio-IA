package eu.kanade.tachiyomi.data.download.ai

import java.io.InputStream
import java.io.OutputStream

internal fun InputStream.copyToChecked(out: OutputStream, checkActive: () -> Unit, limit: Long): Long {
    val buffer = ByteArray(256 * 1024)
    var total = 0L
    while (true) {
        checkActive()
        val count = read(buffer)
        if (count < 0) return total
        total += count
        require(total <= limit) { "Source exceeds the size limit" }
        out.write(buffer, 0, count)
    }
}
