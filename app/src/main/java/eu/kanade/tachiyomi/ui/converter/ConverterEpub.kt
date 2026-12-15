package eu.kanade.tachiyomi.ui.converter

import android.net.Uri
import eu.kanade.tachiyomi.data.download.ai.AiOutput
import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import org.jsoup.Jsoup
import org.jsoup.parser.Parser
import java.io.File
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

private const val MIMETYPE = "application/epub+zip"

internal enum class ConversionIssue {
    UNSUPPORTED,
    NO_IMAGES,
    PROTECTED,
    FAILED,
    FOLDER,
    COMPANION,
    PC_SAVE,
    PC_STORAGE_FULL,
    PC_CONNECTION_LOST,
    ANDROID_STORAGE_FULL,
}

internal class ConversionException(val issue: ConversionIssue) : Exception()

/** Replace supported raster assets in place. The spine, styles, links and text stay in their original entries. */
internal suspend fun upscaleEpub(
    source: File,
    destination: File,
    checkActive: () -> Unit,
    upscale: suspend (ZipFile, ZipEntry, AiOutput, Int, Int) -> File,
) {
    ZipFile(source).use { input ->
        val mimetype = input.getEntry("mimetype") ?: throw ConversionException(ConversionIssue.UNSUPPORTED)
        if (input.getEntry("META-INF/container.xml") == null ||
            mimetype.size != MIMETYPE.length.toLong() ||
            input.getInputStream(mimetype).use { String(it.readBytes(), Charsets.US_ASCII) } != MIMETYPE
        ) {
            throw ConversionException(ConversionIssue.UNSUPPORTED)
        }
        val entries = input.entries().asSequence().toList()
        val images = entries.filter {
            !it.isDirectory && !it.name.startsWith("META-INF/") &&
                epubImageOutput(it.name) != null
        }
        if (images.isEmpty()) throw ConversionException(ConversionIssue.NO_IMAGES)
        verifyEpubImagesAreAccessible(input, images)
        val imageNames = images.mapTo(HashSet()) { it.name }

        ZipOutputStream(destination.outputStream().buffered()).use { output ->
            val type = MIMETYPE.toByteArray(Charsets.US_ASCII)
            output.putNextEntry(
                ZipEntry("mimetype").apply {
                    method = ZipEntry.STORED
                    size = type.size.toLong()
                    crc = CRC32().apply { update(type) }.value
                },
            )
            output.write(type)
            output.closeEntry()
            var page = 0
            for (entry in entries) {
                checkActive()
                if (entry.name == "mimetype") continue
                output.putNextEntry(ZipEntry(entry.name).apply { if (entry.time >= 0) time = entry.time })
                val format = epubImageOutput(entry.name)
                if (entry.name in imageNames && format != null) {
                    val improved = upscale(input, entry, format, ++page, images.size)
                    try {
                        improved.inputStream().use { it.copyToChecked(output, checkActive) }
                    } finally {
                        improved.delete()
                    }
                } else if (!entry.isDirectory) {
                    input.getInputStream(entry).use { it.copyToChecked(output, checkActive, MAX_CONVERTER_FILE_BYTES) }
                }
                output.closeEntry()
            }
        }
    }
}

internal fun epubImageOutput(name: String): AiOutput? = when (name.substringAfterLast('.', "").lowercase()) {
    "jpg", "jpeg" -> AiOutput.JPEG
    "png" -> AiOutput.PNG
    else -> null
}

private fun verifyEpubImagesAreAccessible(zip: ZipFile, images: List<ZipEntry>) {
    if (zip.getEntry("META-INF/rights.xml") != null) throw ConversionException(ConversionIssue.PROTECTED)
    val entry = zip.getEntry("META-INF/encryption.xml") ?: return
    if (entry.size !in 1..1_048_576) throw ConversionException(ConversionIssue.PROTECTED)
    val encryptedPaths = zip.getInputStream(entry).use { Jsoup.parse(it, null, "", Parser.xmlParser()) }
        .getElementsByTag("CipherReference")
        .mapTo(HashSet()) { Uri.decode(it.attr("URI")).removePrefix("./").trimStart('/') }
    if (images.any { it.name in encryptedPaths }) throw ConversionException(ConversionIssue.PROTECTED)
}
