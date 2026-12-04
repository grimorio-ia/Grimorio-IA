package eu.kanade.tachiyomi.ui.reader.bubble

import android.content.Context
import android.graphics.Bitmap
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.TensorBuffer
import kotlin.math.exp

internal class LocalBubbleDetector private constructor(
    private val model: CompiledModel,
    private val channelsFirst: Boolean,
) : AutoCloseable {
    private val inputBuffers = model.createInputBuffers()
    private val outputBuffers = model.createOutputBuffers()

    fun detect(bitmap: Bitmap): List<BubbleDetection> {
        val resized = Bitmap.createScaledBitmap(bitmap, INPUT_SIZE, INPUT_SIZE, true)
        val pixels = IntArray(INPUT_SIZE * INPUT_SIZE)
        try {
            resized.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)
        } finally {
            if (resized !== bitmap) resized.recycle()
        }
        val data = FloatArray(pixels.size * 3)
        pixels.forEachIndexed { index, pixel ->
            for (channel in 0..2) {
                val value = ((pixel shr (16 - channel * 8)) and 255) / 255f
                val offset = if (channelsFirst) channel * pixels.size + index else index * 3 + channel
                data[offset] = (value - MEAN[channel]) / STD[channel]
            }
        }
        inputBuffers.single().writeFloat(data)
        model.run(inputBuffers, outputBuffers)
        val outputs = outputBuffers.map { it.readFloat() }
        val boxes = outputs.single { it.size == QUERIES * 4 }
        val logits = outputs.single { it.size == QUERIES * 5 }
        return decode(boxes, logits)
    }

    override fun close() {
        try {
            inputBuffers.forEach(TensorBuffer::close)
            outputBuffers.forEach(TensorBuffer::close)
        } finally {
            model.close()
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
            val compiled = CompiledModel.create(
                context.assets,
                MODEL_ASSET,
                CompiledModel.Options(Accelerator.GPU),
            )
            return try {
                LocalBubbleDetector(compiled, layout == "NCHW")
            } catch (error: Exception) {
                compiled.close()
                throw error
            }
        }

        internal fun decode(boxes: FloatArray, logits: FloatArray): List<BubbleDetection> = buildList {
            for (query in 0 until QUERIES) {
                val offset = query * 4
                val x = boxes[offset]
                val y = boxes[offset + 1]
                val halfWidth = boxes[offset + 2] / 2
                val halfHeight = boxes[offset + 3] / 2
                val box = BubbleBox.read(x - halfWidth, y - halfHeight, x + halfWidth, y + halfHeight) ?: continue
                addDetection(BubbleKind.PANEL, box, logits[query * 5 + 1], .45f)
                addDetection(BubbleKind.TEXT, box, logits[query * 5 + 2], .40f)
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
