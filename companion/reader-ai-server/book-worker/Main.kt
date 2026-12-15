package dev.nooir.desktop

import dev.nooir.bridge.ArchiveImageType
import dev.nooir.bridge.ExportFormat
import dev.nooir.bridge.ExtendedMetadata
import dev.nooir.bridge.NooirDeviceProfiles
import dev.nooir.desktop.content.Context
import dev.nooir.desktop.graphics.Bitmap
import dev.nooir.desktop.net.Uri
import dev.nooir.mangabridge.ArchiveChapter
import dev.nooir.mangabridge.MangaConversionOptions
import dev.nooir.mangabridge.writeArchiveImage
import dev.nooir.mangabridge.writeEreaderArchive
import org.apache.pdfbox.Loader
import org.apache.pdfbox.rendering.ImageType
import org.apache.pdfbox.rendering.PDFRenderer
import org.json.JSONObject
import java.io.File
import java.io.IOException

fun main(args: Array<String>) {
    try {
        when (args.firstOrNull()) {
            "export" -> export(File(args[1]), File(args[2]))
            "pdf" -> renderPdf(File(args[1]), File(args[2]))
            else -> error("Unknown book worker operation")
        }
    } catch (error: IOException) {
        val target = File(args[2]).absoluteFile.parentFile
        if (target.usableSpace < 1024 * 1024) System.err.println("GRIMORIO_BOOK_DISK_FULL")
        throw error
    }
}

private fun export(manifest: File, file: File) {
    val data = JSONObject(manifest.readText())
    val details = data.getJSONObject("metadata")
    val genres = details.optJSONArray("genres")
    val metadata = ExtendedMetadata(
        title = details.getString("title"),
        author = details.optString("author"),
        artist = details.optString("artist"),
        description = details.optString("description"),
        genres = List(genres?.length() ?: 0) { checkNotNull(genres).getString(it) },
        publisher = details.optString("publisher"),
        language = details.optString("language", "en"),
        series = details.optString("series", details.getString("title")),
        identifier = details.optString("identifier"),
        sourceUrl = details.optString("sourceUrl"),
        status = details.optString("status"),
        rights = details.optString("rights"),
    )
    val entries = data.getJSONArray("chapters")
    val chapters = List(entries.length()) { i ->
        val chapter = entries.getJSONObject(i)
        val inputs = chapter.getJSONArray("files")
        ArchiveChapter(chapter.getString("title"), List(inputs.length()) { index ->
            val input = inputs.getJSONObject(index)
            Uri(File(input.getString("path")), input.getString("name"))
        }, chapter.optBoolean("enhanced"))
    }
    val skipped = writeEreaderArchive(
        Context(manifest.parentFile),
        metadata,
        chapters,
        data.optString("profile").takeIf { it.isNotEmpty() }?.let(NooirDeviceProfiles::forId),
        ExportFormat.valueOf(data.getString("format")),
        MangaConversionOptions.fromToken(data.optString("options")),
        data.getBoolean("preserve"),
        data.optString("imageFormat").takeIf { it.isNotEmpty() }?.let(ArchiveImageType::valueOf),
        file,
        {},
    ) { chapter, total -> println("progress $chapter $total") }
    if (skipped) println("skipped-crop")
}

private fun renderPdf(source: File, output: File) {
    Loader.loadPDF(source).use { document ->
        require(document.numberOfPages in 1..10_000) { "Unsupported PDF page count" }
        val renderer = PDFRenderer(document).apply { isSubsamplingAllowed = true }
        for (index in 0 until document.numberOfPages) {
            val page = document.getPage(index).cropBox
            val scale = (1800f / maxOf(page.width, page.height)).coerceAtMost(3f)
            require(scale > 0 && scale.isFinite())
            val bitmap = Bitmap(renderer.renderImage(index, scale, ImageType.RGB))
            try {
                File(output, "%05d.jpg".format(index + 1)).outputStream().buffered().use {
                    bitmap.writeArchiveImage(ArchiveImageType.JPEG, it)
                }
            } finally { bitmap.recycle() }
            println("progress ${index + 1} ${document.numberOfPages}")
        }
    }
}
