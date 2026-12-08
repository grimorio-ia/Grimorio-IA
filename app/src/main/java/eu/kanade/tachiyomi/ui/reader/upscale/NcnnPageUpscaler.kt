package eu.kanade.tachiyomi.ui.reader.upscale

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Build
import eu.kanade.tachiyomi.data.download.ai.AiOutput
import eu.kanade.tachiyomi.data.download.ai.LocalAiScale
import eu.kanade.tachiyomi.data.download.ai.sha256
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import logcat.LogPriority
import okio.BufferedSource
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal class NcnnPageUpscaler(
    private val app: Application,
) {

    private data class RuntimeFiles(
        val directory: File,
        val binary: File,
    )

    private val runtimeLock = Any()

    @Volatile
    private var runtimeFiles: RuntimeFiles? = null

    @Volatile
    private var runtimeInitFailure: Throwable? = null

    @Volatile
    private var lastErrorMessage: String? = null

    fun consumeLastErrorMessage(): String? {
        return lastErrorMessage.also { lastErrorMessage = null }
    }

    fun isSupportedOnThisDevice(): Boolean {
        return Build.SUPPORTED_ABIS.any { it == SUPPORTED_ABI }
    }

    fun downloadPipelineIdentity(): String {
        val runtime = getOrCreateRuntime()
        val modelDir = getOrInstallModel(runtime, LocalAiScale.X2)
        val files = listOf(runtime.binary, File(runtime.binary.parentFile, LIBRARY_NAME)) +
            modelFiles(LocalAiScale.X2).map { File(modelDir, it) }
        val hashes = files.joinToString("|") { file -> file.inputStream().use { it.sha256() } }
        return "$RUNTIME_VERSION_DIR|${Build.FINGERPRINT}|$hashes"
    }

    suspend fun upscaleSource(source: BufferedSource): ByteArray? =
        upscale(source, AiOutput.JPEG, LocalAiScale.X2) { it.readBytes() }

    suspend fun upscaleToFile(
        source: BufferedSource,
        output: AiOutput,
        destination: File,
        scale: LocalAiScale = LocalAiScale.X2,
    ): Boolean = upscale(source, output, scale) { result ->
        if (!result.renameTo(destination)) result.copyTo(destination, overwrite = true)
        true
    } ?: false

    private suspend fun <T> upscale(
        source: BufferedSource,
        output: AiOutput,
        scale: LocalAiScale,
        readResult: (File) -> T,
    ): T? {
        require(output in AiOutput.localFormats)
        lastErrorMessage = null
        if (!isSupportedOnThisDevice()) {
            lastErrorMessage = "AI upscale requires an arm64-v8a device"
            return null
        }

        val runtime = getOrCreateRuntime()
        val workDir = File(runtime.directory, WORK_DIR_NAME).apply { mkdirs() }
        val sourceBytes = source.peek().readByteArray()
        if (sourceBytes.isEmpty()) {
            return null
        }

        val token = UUID.randomUUID().toString()
        val inputKind = detectInputKind(sourceBytes)
        val inputFile = File(workDir, "input-$token.${inputKind.inputExtension}")
        val outputFile = File(workDir, "output-$token.${output.extension}")

        return try {
            writeInputFile(
                sourceBytes = sourceBytes,
                inputKind = inputKind,
                inputFile = inputFile,
            )
            runInference(
                runtime = runtime,
                inputFile = inputFile,
                outputFile = outputFile,
                modelDir = getOrInstallModel(runtime, scale),
                scale = scale,
                output = output,
            )
            if (!outputFile.isFile || outputFile.length() == 0L) {
                lastErrorMessage = "AI upscale finished without creating an output image"
                logcat(LogPriority.WARN) { "AI upscale finished without an output file for ${inputFile.name}" }
                null
            } else {
                lastErrorMessage = null
                readResult(outputFile)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            lastErrorMessage = e.message ?: e.javaClass.simpleName
            logcat(LogPriority.WARN, e) { "Failed to run ncnn AI upscale for ${inputFile.name}" }
            null
        } finally {
            inputFile.delete()
            outputFile.delete()
        }
    }

    private fun writeInputFile(
        sourceBytes: ByteArray,
        inputKind: InputKind,
        inputFile: File,
    ) {
        inputFile.parentFile?.mkdirs()
        when (inputKind) {
            InputKind.Jpeg, InputKind.Png -> inputFile.writeBytes(sourceBytes)
            InputKind.Webp, InputKind.Gif, InputKind.Unknown -> normalizeToPng(sourceBytes, inputFile)
        }
    }

    private fun normalizeToPng(
        sourceBytes: ByteArray,
        outputFile: File,
    ) {
        val bitmap = BitmapFactory.decodeByteArray(sourceBytes, 0, sourceBytes.size)
            ?: error("Failed to decode source image for AI normalization")
        bitmap.useAndRecycle {
            outputFile.outputStream().use { stream ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream)) {
                    "Failed to write normalized PNG input"
                }
            }
        }
    }

    private suspend fun runInference(
        runtime: RuntimeFiles,
        inputFile: File,
        outputFile: File,
        modelDir: File,
        scale: LocalAiScale,
        output: AiOutput,
    ) {
        val processBuilder = ProcessBuilder("sh")
        processBuilder.directory(runtime.directory)
        processBuilder.redirectErrorStream(true)

        val process = processBuilder.start()
        val processOutput = StringBuilder()
        val readerThread = thread(start = true, isDaemon = true, name = "ncnn-stdout") {
            try {
                process.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        processOutput.appendLine(line)
                    }
                }
            } catch (_: InterruptedIOException) {
                // Expected when the process is cancelled and its pipe is closed externally.
            } catch (_: IOException) {
                // Expected during process teardown.
            } catch (e: Throwable) {
                if (process.isAlive) {
                    logcat(LogPriority.WARN, e) { "Failed to read ncnn process output" }
                }
            }
        }

        process.outputStream.bufferedWriter().use { writer ->
            writer.appendLine("cd ${runtime.directory.absolutePath.shellEscape()}")
            writer.appendLine(
                "export LD_LIBRARY_PATH=${checkNotNull(runtime.binary.parentFile).absolutePath.shellEscape()}",
            )
            writer.appendLine("export TMPDIR=${runtime.directory.absolutePath.shellEscape()}")
            writer.appendLine("export OMP_NUM_THREADS=1")
            writer.appendLine("export OMP_THREAD_LIMIT=1")
            writer.appendLine("export OMP_WAIT_POLICY=PASSIVE")
            writer.appendLine("export KMP_BLOCKTIME=0")
            val command = buildList {
                add(runtime.binary.absolutePath)
                add("-i")
                add(inputFile.absolutePath)
                add("-o")
                add(outputFile.absolutePath)
                add("-s")
                add(scale.factor.toString())
                add("-t")
                add(TILE_SIZE.toString())
                add("-m")
                add(modelDir.absolutePath)
                add("-f")
                add(output.extension)
                add("-g")
                add(GPU_ID.toString())
                add("-j")
                add(JOB_SPEC)
            }.joinToString(" ") { it.shellEscape() }
            writer.appendLine(
                "if command -v nice >/dev/null 2>&1; then exec nice -n $PROCESS_NICE $command; else exec $command; fi",
            )
        }

        val timeoutAt = System.nanoTime() + TimeUnit.MINUTES.toNanos(PROCESS_TIMEOUT_MINUTES)
        try {
            while (true) {
                currentCoroutineContext().ensureActive()
                if (process.waitFor(PROCESS_POLL_MILLIS, TimeUnit.MILLISECONDS)) {
                    break
                }
                if (System.nanoTime() >= timeoutAt) {
                    process.destroyForcibly()
                    process.waitFor(2, TimeUnit.SECONDS)
                    error("ncnn process timed out after ${PROCESS_TIMEOUT_MINUTES} minutes")
                }
            }
        } catch (e: CancellationException) {
            process.destroyForcibly()
            process.waitFor(2, TimeUnit.SECONDS)
            throw e
        } finally {
            runCatching { process.inputStream.close() }
            readerThread.join(1_000)
        }

        val exitCode = process.exitValue()
        if (exitCode != 0) {
            error("ncnn process failed with exit code $exitCode\n$processOutput")
        }
    }

    private fun getOrCreateRuntime(): RuntimeFiles {
        runtimeFiles?.let { return it }
        runtimeInitFailure?.let { throw IllegalStateException("AI runtime is unavailable", it) }

        return synchronized(runtimeLock) {
            runtimeFiles?.let { return@synchronized it }
            runtimeInitFailure?.let { throw IllegalStateException("AI runtime is unavailable", it) }

            runCatching {
                val nativeDirectory = File(app.applicationInfo.nativeLibraryDir)
                val binary = File(nativeDirectory, BINARY_NAME)
                check(binary.canExecute() && File(nativeDirectory, LIBRARY_NAME).isFile) {
                    "The installed ARM64 AI runtime is unavailable"
                }
                val workDirectory = File(File(app.cacheDir, RUNTIME_ROOT_DIR), RUNTIME_VERSION_DIR)
                check(workDirectory.isDirectory || workDirectory.mkdirs()) {
                    "Could not create the AI workspace"
                }
                RuntimeFiles(directory = workDirectory, binary = binary)
            }
                .onFailure { runtimeInitFailure = it }
                .getOrThrow()
                .also { runtimeFiles = it }
        }
    }

    private fun getOrInstallModel(runtime: RuntimeFiles, scale: LocalAiScale): File = synchronized(runtimeLock) {
        val directory = when (scale) {
            LocalAiScale.X2 -> "models-Real-ESRGANv3-anime"
            LocalAiScale.X4 -> "models-Real-ESRGAN-anime"
        }
        val modelDir = File(runtime.directory, directory).apply { mkdirs() }
        modelFiles(scale).forEach { fileName ->
            val modelFile = File(modelDir, fileName)
            if (!modelFile.isFile || modelFile.length() == 0L) {
                val temporary = File(modelDir, "$fileName.partial")
                try {
                    app.assets.open("$RUNTIME_ASSET_ROOT/$directory/$fileName").use { assetStream ->
                        temporary.outputStream().use { outputStream -> assetStream.copyTo(outputStream) }
                    }
                    check(temporary.length() > 0L && temporary.renameTo(modelFile)) {
                        "Failed to install the ${scale.factor}× AI model"
                    }
                } finally {
                    temporary.delete()
                }
            }
        }
        modelDir
    }

    private fun modelFiles(scale: LocalAiScale) = listOf("x${scale.factor}.bin", "x${scale.factor}.param")

    private fun detectInputKind(sourceBytes: ByteArray): InputKind {
        return when {
            sourceBytes.size >= 4 &&
                sourceBytes[0] == 0xFF.toByte() &&
                sourceBytes[1] == 0xD8.toByte() &&
                sourceBytes[2] == 0xFF.toByte() -> InputKind.Jpeg
            sourceBytes.size >= 8 &&
                sourceBytes[0] == 0x89.toByte() &&
                sourceBytes[1] == 0x50.toByte() &&
                sourceBytes[2] == 0x4E.toByte() &&
                sourceBytes[3] == 0x47.toByte() -> InputKind.Png
            sourceBytes.size >= 4 &&
                sourceBytes[0] == 'G'.code.toByte() &&
                sourceBytes[1] == 'I'.code.toByte() &&
                sourceBytes[2] == 'F'.code.toByte() &&
                sourceBytes[3] == '8'.code.toByte() -> InputKind.Gif
            sourceBytes.size >= 12 &&
                sourceBytes[0] == 'R'.code.toByte() &&
                sourceBytes[1] == 'I'.code.toByte() &&
                sourceBytes[2] == 'F'.code.toByte() &&
                sourceBytes[3] == 'F'.code.toByte() &&
                sourceBytes[8] == 'W'.code.toByte() &&
                sourceBytes[9] == 'E'.code.toByte() &&
                sourceBytes[10] == 'B'.code.toByte() &&
                sourceBytes[11] == 'P'.code.toByte() -> InputKind.Webp
            else -> InputKind.Unknown
        }
    }

    private enum class InputKind(
        val inputExtension: String,
    ) {
        Jpeg("jpg"),
        Png("png"),
        Gif("png"),
        Webp("png"),
        Unknown("png"),
    }

    companion object {
        private const val SUPPORTED_ABI = "arm64-v8a"
        private const val GPU_ID = 0
        private const val JOB_SPEC = "1:1:1"
        private const val PROCESS_NICE = 7
        private const val PROCESS_TIMEOUT_MINUTES = 10L
        private const val PROCESS_POLL_MILLIS = 250L

        private const val RUNTIME_ROOT_DIR = "reader_ai_runtime_ncnn"
        private const val RUNTIME_VERSION_DIR = "realesrgan-anime-v9-fast-r2"
        private const val WORK_DIR_NAME = "work"

        private const val RUNTIME_ASSET_ROOT = "ai/ncnn/arm64"
        private const val TILE_SIZE = 128
        private const val BINARY_NAME = "libgrimorio_realsr_exec.so"
        private const val LIBRARY_NAME = "libncnn.so"
    }
}

private fun String.shellEscape(): String {
    return "'" + replace("'", "'\\''") + "'"
}

private inline fun <T> Bitmap.useAndRecycle(block: (Bitmap) -> T): T {
    return try {
        block(this)
    } finally {
        recycle()
    }
}
