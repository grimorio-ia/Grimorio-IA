package dev.nooir.desktop.graphics

import java.awt.AlphaComposite
import java.awt.RenderingHints
import java.awt.geom.AffineTransform
import java.awt.image.BufferedImage
import java.io.InputStream
import java.io.OutputStream
import javax.imageio.ImageIO
import javax.imageio.ImageReader
import javax.imageio.stream.MemoryCacheImageInputStream
import javax.imageio.stream.MemoryCacheImageOutputStream

internal object Color {
    const val WHITE = -1
    fun alpha(value: Int) = value ushr 24
    fun red(value: Int) = value ushr 16 and 255
    fun green(value: Int) = value ushr 8 and 255
    fun blue(value: Int) = value and 255
    fun rgb(r: Int, g: Int, b: Int) = (255 shl 24) or (r shl 16) or (g shl 8) or b
}

internal data class Rect(val left: Int, val top: Int, val right: Int, val bottom: Int) {
    fun width() = right - left
    fun height() = bottom - top
}

internal class Paint(val flags: Int) {
    companion object { const val FILTER_BITMAP_FLAG = 2 }
}

internal class Bitmap(internal val image: BufferedImage) {
    enum class Config { ARGB_8888 }
    enum class CompressFormat { PNG, JPEG }

    val width get() = image.width
    val height get() = image.height
    private var alpha = image.colorModel.hasAlpha()
    fun hasAlpha() = alpha
    fun setHasAlpha(value: Boolean) { alpha = value }
    fun getPixel(x: Int, y: Int) = image.getRGB(x, y)
    fun getPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        image.getRGB(x, y, w, h, pixels, offset, stride)
    }
    fun setPixels(pixels: IntArray, offset: Int, stride: Int, x: Int, y: Int, w: Int, h: Int) {
        image.setRGB(x, y, w, h, pixels, offset, stride)
    }
    fun recycle() = image.flush()

    fun compress(format: CompressFormat, quality: Int, output: OutputStream): Boolean {
        if (format == CompressFormat.PNG) return ImageIO.write(image, "png", output)
        val rgb = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
        val graphics = rgb.createGraphics()
        try {
            graphics.color = java.awt.Color.WHITE
            graphics.fillRect(0, 0, width, height)
            graphics.drawImage(image, 0, 0, null)
        } finally { graphics.dispose() }
        val writer = ImageIO.getImageWritersByFormatName("jpeg").next()
        try {
            MemoryCacheImageOutputStream(output).use {
                writer.output = it
                val settings = writer.defaultWriteParam
                settings.compressionMode = javax.imageio.ImageWriteParam.MODE_EXPLICIT
                settings.compressionQuality = quality / 100f
                writer.write(null, javax.imageio.IIOImage(rgb, null, null), settings)
            }
        } finally {
            writer.dispose()
            rgb.flush()
        }
        return true
    }

    @Suppress("UNUSED_PARAMETER")
    companion object {
        fun createBitmap(width: Int, height: Int, config: Config) =
            Bitmap(BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB))
        fun createBitmap(pixels: IntArray, width: Int, height: Int, config: Config) =
            createBitmap(width, height, config).apply { setPixels(pixels, 0, width, 0, 0, width, height) }
        fun createBitmap(source: Bitmap, left: Int, top: Int, width: Int, height: Int): Bitmap =
            Bitmap(source.image.getSubimage(left, top, width, height))
        fun createScaledBitmap(source: Bitmap, width: Int, height: Int, filter: Boolean): Bitmap =
            createBitmap(width, height, Config.ARGB_8888).apply {
                Canvas(this).drawBitmap(source, null, Rect(0, 0, width, height), if (filter) Paint(2) else null)
            }
    }
}

internal class Canvas(private val bitmap: Bitmap) {
    private var transform = AffineTransform()
    private val saved = ArrayDeque<AffineTransform>()
    fun save() { saved.addLast(AffineTransform(transform)) }
    fun restore() { transform = saved.removeLast() }
    fun translate(x: Float, y: Float) = transform.translate(x.toDouble(), y.toDouble())
    fun rotate(degrees: Float) = transform.rotate(Math.toRadians(degrees.toDouble()))

    fun drawColor(color: Int) {
        val graphics = bitmap.image.createGraphics()
        try {
            graphics.composite = AlphaComposite.Src
            graphics.color = java.awt.Color(color, true)
            graphics.fillRect(0, 0, bitmap.width, bitmap.height)
        } finally { graphics.dispose() }
    }

    fun drawBitmap(source: Bitmap, bounds: Rect?, target: Rect, paint: Paint?) {
        val crop = bounds ?: Rect(0, 0, source.width, source.height)
        val graphics = bitmap.image.createGraphics()
        try {
            graphics.transform = transform
            if (paint?.flags == Paint.FILTER_BITMAP_FLAG) {
                graphics.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BILINEAR)
            }
            graphics.drawImage(
                source.image, target.left, target.top, target.right, target.bottom,
                crop.left, crop.top, crop.right, crop.bottom, null,
            )
        } finally { graphics.dispose() }
    }
}

internal object BitmapFactory {
    class Options { var inPreferredConfig = Bitmap.Config.ARGB_8888 }
}

internal class BitmapRegionDecoder private constructor(
    private val input: MemoryCacheImageInputStream,
    private val reader: ImageReader,
) {
    val width get() = reader.getWidth(0)
    val height get() = reader.getHeight(0)
    @Suppress("UNUSED_PARAMETER")
    fun decodeRegion(crop: Rect, options: BitmapFactory.Options): Bitmap? = decode(1, crop)
    fun decode(sample: Int, region: Rect? = null): Bitmap {
        val options = reader.defaultReadParam
        options.setSourceSubsampling(sample, sample, 0, 0)
        region?.let { options.sourceRegion = java.awt.Rectangle(it.left, it.top, it.width(), it.height()) }
        return Bitmap(reader.read(0, options))
    }
    fun recycle() { reader.dispose(); input.close() }
    fun info() = Triple(width, height, when (reader.formatName.lowercase()) {
        "jpg", "jpeg" -> "image/jpeg"
        else -> "image/${reader.formatName.lowercase()}"
    })
    companion object {
        @Suppress("UNUSED_PARAMETER")
        fun newInstance(stream: InputStream, shareable: Boolean): BitmapRegionDecoder? {
            val input = MemoryCacheImageInputStream(stream)
            val readers = ImageIO.getImageReaders(input)
            if (!readers.hasNext()) { input.close(); return null }
            val reader = readers.next()
            reader.setInput(input, false, true)
            return BitmapRegionDecoder(input, reader)
        }
    }
}
