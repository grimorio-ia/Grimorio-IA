package eu.kanade.tachiyomi.ui.reader.bubble

import android.content.Context
import android.graphics.Bitmap
import org.tensorflow.lite.Interpreter
import org.tensorflow.lite.gpu.GpuDelegate
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.exp

internal class LocalBubbleDetector private constructor(
    private val interpreter: Interpreter,
    private val delegate: GpuDelegate,
    private val channelsFirst: Boolean,
) : AutoCloseable {
    private val inputBuffer = floats(INPUT_SIZE * INPUT_SIZE * 3)
    private val boxesBuffer = floats(QUERIES * 4)
    private val logitsBuffer = floats(QUERIES * 5)
    private val outputBuffers = (0 until interpreter.outputTensorCount).associateWith { index ->
        when (interpreter.getOutputTensor(index).shape().toList()) {
            listOf(1, QUERIES, 4) -> boxesBuffer
            listOf(1, QUERIES, 5) -> logitsBuffer
            else -> error("Unexpected Bubble Zoom output shape")
        }
    }

    init {
        check(outputBuffers.size == 2 && boxesBuffer in outputBuffers.values && logitsBuffer in outputBuffers.values)
    }

    fun detect(bitmap: Bitmap): List<BubbleDetection> {
        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        try {
            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
        inputBuffer.clear()
        val data = inputBuffer.asFloatBuffer()
        pixels.forEachIndexed { index, pixel ->
            for (channel in 0..2) {
                val value = ((pixel shr (16 - channel * 8)) and 255) / 255f
                val offset = if (channelsFirst) channel * pixels.size + index else index * 3 + channel
                data.put(offset, (value - MEAN[channel]) / STD[channel])
            }
        }
        boxesBuffer.clear()
        logitsBuffer.clear()
        interpreter.runForMultipleInputsOutputs(arrayOf(inputBuffer), outputBuffers)
        boxesBuffer.rewind()
        logitsBuffer.rewind()
        val boxes = FloatArray(QUERIES * 4).also { boxesBuffer.asFloatBuffer().get(it) }
        val logits = FloatArray(QUERIES * 5).also { logitsBuffer.asFloatBuffer().get(it) }
        return decode(boxes, logits)
    }

    override fun close() {
        try {
            interpreter.close()
        } finally {
            delegate.close()
        }
    }

    companion object {
        private const val ASSET_DIRECTORY = "bubble_zoom"
        private const val MODEL_ASSET = "$ASSET_DIRECTORY/model.tflite"
        private const val LAYOUT_ASSET = "$ASSET_DIRECTORY/layout.txt"
        private const val INPUT_SIZE = 576
        private const val QUERIES = 300
        private val MEAN = floatArrayOf(.485f, .456f, .406f)
        private val STD = floatArrayOf(.229f, .224f, .225f)

        fun isAvailable(context: Context): Boolean = context.assets.list(ASSET_DIRECTORY)
            ?.let { "model.tflite" in it && "layout.txt" in it } == true

        fun open(context: Context): LocalBubbleDetector {
            val layout = context.assets.open(LAYOUT_ASSET).bufferedReader().use { it.readText().trim() }
            check(layout == "NCHW" || layout == "NHWC")
            val weights = context.assets.openFd(MODEL_ASSET).use { asset ->
                asset.createInputStream().use { input ->
                    input.channel.map(FileChannel.MapMode.READ_ONLY, asset.startOffset, asset.declaredLength)
                }
            }
            val delegate = GpuDelegate(GpuDelegate.Options().setPrecisionLossAllowed(true))
            val interpreter = try {
                Interpreter(weights, Interpreter.Options().addDelegate(delegate))
            } catch (error: Exception) {
                delegate.close()
                throw error
            }
            return try {
                LocalBubbleDetector(interpreter, delegate, layout == "NCHW")
            } catch (error: Exception) {
                try {
                    interpreter.close()
                } finally {
                    delegate.close()
                }
                throw error
            }
        }

        private fun floats(size: Int) =
            ByteBuffer.allocateDirect(size * Float.SIZE_BYTES).order(ByteOrder.nativeOrder())

        internal fun decode(boxes: FloatArray, logits: FloatArray): List<BubbleDetection> = buildList {
            for (query in 0 until QUERIES) {
                val offset = query * 4
                val x = boxes[offset]
                val y = boxes[offset + 1]
                val halfWidth = boxes[offset + 2] / 2
                val halfHeight = boxes[offset + 3] / 2
                val box = BubbleBox.read(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight) ?: continue
                addDetection(BubbleKind.PANEL, box, logits[query * 5 + 1], .45f)
                addDetection(BubbleKind.TEXT, box, logits[query * 5 + 2], BubbleRecovery.CANDIDATE_THRESHOLD)
            }
        }.sortedByDescending { it.score }.take(120)

        private fun MutableList<BubbleDetection>.addDetection(
            kind: BubbleKind,
            box: BubbleBox,
            logit: Float,
            threshold: Float,
        ) {
            if (!logit.isFinite()) return
            val score = (1.0 / (1.0 + exp(-logit.toDouble()))).toFloat()
            if (score >= threshold) add(BubbleDetection(kind, box, score))
        }
    }
}
