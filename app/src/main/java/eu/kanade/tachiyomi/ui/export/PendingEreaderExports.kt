package eu.kanade.tachiyomi.ui.export

import dev.nooir.bridge.ExportFormat
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption

internal data class PendingEreaderExport(
    val session: Int,
    val location: ExportScreenLocation,
    val result: EreaderExportResult,
    val format: ExportFormat,
)

internal class PendingEreaderExports(private val root: File) {
    fun load(): List<PendingEreaderExport> = root.listFiles().orEmpty().mapNotNull { directory ->
        val session = directory.name.toIntOrNull()?.takeIf { it > 0 } ?: return@mapNotNull null
        runCatching {
            val manifest = Json.decodeFromString<Manifest>(File(directory, MANIFEST).readText())
            val file = File(directory, manifest.filename).canonicalFile
            check(file.parentFile == directory.canonicalFile && file.isFile && file.length() == manifest.bytes)
            check(manifest.bytes > 0)
            PendingEreaderExport(
                session,
                manifest.location,
                EreaderExportResult(file, manifest.skippedMarginCrop),
                manifest.format,
            )
        }.getOrNull()
    }.sortedByDescending { it.session }

    fun keep(export: PendingEreaderExport): PendingEreaderExport {
        val file = export.result.file
        val workspace = checkNotNull(file.parentFile)
        val length = file.length()
        check(length > 0 && file.isFile)
        val directory = File(root, export.session.toString())
        Files.createDirectories(root.toPath())
        check(!directory.exists())
        val manifest = Manifest(file.name, length, export.location, export.format, export.result.skippedMarginCrop)
        File(workspace, MANIFEST).writeText(Json.encodeToString(manifest))
        Files.move(workspace.toPath(), directory.toPath(), StandardCopyOption.ATOMIC_MOVE)
        return export.copy(result = export.result.copy(file = File(directory, file.name)))
    }

    fun remove(export: PendingEreaderExport) {
        val workspace = checkNotNull(export.result.file.parentFile)
        if (workspace.parentFile?.canonicalFile == root.canonicalFile) {
            val retired = File(root, ".removed-" + export.session)
            Files.move(workspace.toPath(), retired.toPath(), StandardCopyOption.ATOMIC_MOVE)
            retired.deleteRecursively()
        } else {
            // A legacy export whose promotion failed is still available from the old cache.
            check(workspace.deleteRecursively())
        }
    }

    @Serializable
    private data class Manifest(
        val filename: String,
        val bytes: Long,
        val location: ExportScreenLocation,
        val format: ExportFormat,
        val skippedMarginCrop: Boolean,
    )

    private companion object {
        const val MANIFEST = "pending-export.json"
    }
}
