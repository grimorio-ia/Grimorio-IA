package eu.kanade.tachiyomi.ui.export

import eu.kanade.tachiyomi.data.download.ai.copyToChecked
import okio.blackholeSink
import okio.buffer
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.security.DigestInputStream
import java.security.MessageDigest

internal enum class ExportSaveStage { COPYING, VERIFYING }

internal data class ExportSaveProgress(val stage: ExportSaveStage, val percent: Int)

internal class ExportDestinationOccupied : IOException("The selected export destination already contains data")

internal class ExportPartialFileRemains(cause: Exception) : IOException("Could not remove the incomplete export", cause)

internal fun saveVerifiedExport(
    source: File,
    openDestination: () -> InputStream,
    writeDestination: () -> OutputStream,
    removeDestination: () -> Boolean,
    checkActive: () -> Unit,
    onProgress: (ExportSaveProgress) -> Unit,
    destinationIsNew: Boolean = false,
    checkDestinationSpace: (Long) -> Unit = {},
) {
    saveVerifiedExport(
        source = source::inputStream,
        expectedSize = source.length(),
        expectedDigest = null,
        openDestination = openDestination,
        writeDestination = writeDestination,
        removeDestination = removeDestination,
        checkActive = checkActive,
        onProgress = onProgress,
        destinationIsNew = destinationIsNew,
        checkDestinationSpace = checkDestinationSpace,
    )
}

internal fun saveVerifiedExport(
    source: () -> InputStream,
    expectedSize: Long,
    expectedDigest: ByteArray?,
    openDestination: () -> InputStream,
    writeDestination: () -> OutputStream,
    removeDestination: () -> Boolean,
    checkActive: () -> Unit,
    onProgress: (ExportSaveProgress) -> Unit,
    destinationIsNew: Boolean = false,
    checkDestinationSpace: (Long) -> Unit = {},
) {
    // The system picker can also return a file the user selected for replacement.
    if (!destinationIsNew) {
        openDestination().use { if (it.read() != -1) throw ExportDestinationOccupied() }
    }
    try {
        checkActive()
        check(expectedSize > 0) { "The prepared export is empty or missing" }
        checkDestinationSpace(expectedSize)
        val sourceDigest = MessageDigest.getInstance("SHA-256")
        val destinationDigest = MessageDigest.getInstance("SHA-256")

        fun progressReporter(stage: ExportSaveStage): (Long) -> Unit {
            var lastPercent = 0
            onProgress(ExportSaveProgress(stage, lastPercent))
            return { bytes ->
                val percent = (100.0 * bytes / expectedSize).toInt()
                if (percent != lastPercent) {
                    lastPercent = percent
                    onProgress(ExportSaveProgress(stage, percent))
                }
            }
        }

        val onCopied = progressReporter(ExportSaveStage.COPYING)
        val copied = DigestInputStream(source(), sourceDigest).use { input ->
            writeDestination().use { output ->
                input.copyToChecked(output, checkActive, expectedSize, onCopied)
            }
        }
        val actualDigest = sourceDigest.digest()
        check(
            copied == expectedSize && (expectedDigest == null || MessageDigest.isEqual(expectedDigest, actualDigest)),
        ) {
            "The prepared export was truncated or changed during copying"
        }

        checkActive()
        val onVerified = progressReporter(ExportSaveStage.VERIFYING)
        val saved = DigestInputStream(openDestination(), destinationDigest).use { input ->
            blackholeSink().buffer().outputStream().use { discard ->
                input.copyToChecked(discard, checkActive, expectedSize, onVerified)
            }
        }
        check(saved == expectedSize && MessageDigest.isEqual(actualDigest, destinationDigest.digest())) {
            "The saved export does not match the prepared file"
        }
        checkActive()
    } catch (e: Exception) {
        if (!runCatching(removeDestination).getOrDefault(false)) throw ExportPartialFileRemains(e)
        throw e
    }
}
