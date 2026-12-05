package eu.kanade.tachiyomi.ui.reader.bubble

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.Closeable
import java.nio.FloatBuffer
import kotlin.math.ceil
import kotlin.math.roundToInt

internal class MobileBubbleContour private constructor(
    private val env: OrtEnvironment,
    private val encoder: OrtSession,
    private val decoder: OrtSession,
) : Closeable {
    fun detect(image: Bitmap, text: BubbleBox): String? {
        val width = image.width
        val height = image.height
        val scale = SIZE.toFloat() / maxOf(width, height)
        val w = (width * scale).roundToInt().coerceIn(1, SIZE)
        val h = (height * scale).roundToInt().coerceIn(1, SIZE)
        val scaled = Bitmap.createScaledBitmap(image, w, h, true)
        val source = IntArray(w * h)
        try {
            scaled.getPixels(source, 0, w, 0, 0, w, h)
        } finally {
            if (scaled !== image) scaled.recycle()
        }
        val channels = FloatArray(3 * SIZE * SIZE)
        for (row in 0 until h) {
            for (column in 0 until w) {
                val pixel = source[row * w + column]
                val index = row * SIZE + column
                channels[index] = ((pixel shr 16 and 255) - 123.675f) / 58.395f
                channels[SIZE * SIZE + index] = ((pixel shr 8 and 255) - 116.28f) / 57.12f
                channels[2 * SIZE * SIZE + index] = ((pixel and 255) - 103.53f) / 57.375f
            }
        }
        tensor(channels, 1, 3, SIZE.toLong(), SIZE.toLong()).use { input ->
            encoder.run(mapOf("image" to input)).use { encoded ->
                val embedding = encoded[0] as OnnxTensor
                return decode(embedding, text, w, h, width, height)
            }
        }
    }

    private fun decode(embedding: OnnxTensor, text: BubbleBox, w: Int, h: Int, width: Int, height: Int): String? {
        val horizontal = text.width * .55f
        val vertical = text.height * .65f
        val prompts = floatArrayOf(
            (text.left - horizontal).coerceAtLeast(0f) * w,
            (text.top - vertical).coerceAtLeast(0f) * h,
            (text.right + horizontal).coerceAtMost(1f) * w,
            (text.bottom + vertical).coerceAtMost(1f) * h,
            text.centerX * w,
            text.centerY * h,
        )
        tensor(prompts, 1, 3, 2).use { points ->
            tensor(floatArrayOf(2f, 3f, 1f), 1, 3).use { labels ->
                tensor(FloatArray(256 * 256), 1, 1, 256, 256).use { mask ->
                    tensor(floatArrayOf(0f), 1).use { hasMask ->
                        tensor(floatArrayOf(height.toFloat(), width.toFloat()), 2).use { size ->
                            val inputs = mapOf(
                                "image_embeddings" to embedding,
                                "point_coords" to points,
                                "point_labels" to labels,
                                "mask_input" to mask,
                                "has_mask_input" to hasMask,
                                "orig_im_size" to size,
                            )
                            decoder.run(inputs, setOf("masks", "iou_predictions")).use { output ->
                                val logits = (output.get("masks").orElseThrow() as OnnxTensor).floatBuffer
                                val scores = (output.get("iou_predictions").orElseThrow() as OnnxTensor).floatBuffer
                                for (index in (0 until scores.limit()).sortedByDescending { scores[it] }) {
                                    val confidence = scores[index]
                                    if (!confidence.isFinite() || confidence < .65f) continue
                                    val start = index * width * height
                                    val pixels = IntArray(CONTOUR_SIZE * CONTOUR_SIZE) { i ->
                                        val px = ((i % CONTOUR_SIZE) * width) / CONTOUR_SIZE
                                        val py = ((i / CONTOUR_SIZE) * height) / CONTOUR_SIZE
                                        if (logits[start + py * width + px] > 0f) -1 else 0xFF000000.toInt()
                                    }
                                    if (!coversText(pixels, text)) continue
                                    val bitmap = Bitmap.createBitmap(
                                        pixels,
                                        CONTOUR_SIZE,
                                        CONTOUR_SIZE,
                                        Bitmap.Config.ARGB_8888,
                                    )
                                    return try {
                                        encodeContour(bitmap)
                                    } finally {
                                        bitmap.recycle()
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
        return null
    }

    private fun coversText(mask: IntArray, text: BubbleBox): Boolean {
        val l = (text.left * CONTOUR_SIZE).toInt()
        val t = (text.top * CONTOUR_SIZE).toInt()
        val r = ceil(text.right * CONTOUR_SIZE).toInt()
        val b = ceil(text.bottom * CONTOUR_SIZE).toInt()
        var inside = 0
        for (y in t until b) {
            for (x in l until r) {
                if (mask[y * CONTOUR_SIZE + x] == -1) inside++
            }
        }
        return inside >= (b - t) * (r - l) * .88f && mask.count { it == -1 } <= mask.size * .82f
    }

    private fun tensor(data: FloatArray, vararg shape: Long): OnnxTensor =
        OnnxTensor.createTensor(env, FloatBuffer.wrap(data), shape)

    override fun close() {
        decoder.use { encoder.close() }
    }

    companion object {
        private const val SIZE = 1024

        fun open(context: Context): MobileBubbleContour {
            val env = OrtEnvironment.getEnvironment()
            return OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(2)
                val encoder = context.assets.open("bubble_contour/encoder.onnx").use {
                    env.createSession(it.readBytes(), options)
                }
                try {
                    val decoder = context.assets.open("bubble_contour/decoder.onnx").use {
                        env.createSession(it.readBytes(), options)
                    }
                    MobileBubbleContour(env, encoder, decoder)
                } catch (error: Throwable) {
                    encoder.close()
                    throw error
                }
            }
        }
    }
}
