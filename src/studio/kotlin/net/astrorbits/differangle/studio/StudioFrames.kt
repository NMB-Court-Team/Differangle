package net.astrorbits.differangle.studio

import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveQuality
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.imageio.IIOImage
import javax.imageio.ImageIO
import javax.imageio.ImageWriteParam
import javax.imageio.stream.MemoryCacheImageOutputStream

internal data class StudioFrame(val video: ByteArray?, val audio: ByteArray? = null, val second: ByteArray? = null)

internal class FrameTooLarge : IllegalStateException("Video exceeds the live packet size limit")

internal class StudioFrames(private val quality: LiveQuality) : AutoCloseable {
    private val image = BufferedImage(quality.width, quality.height, BufferedImage.TYPE_INT_RGB)
    private val pixels = (image.raster.dataBuffer as DataBufferInt).data
    private val writer = ImageIO.getImageWritersByFormatName("JPEG").next()
    private val params = writer.defaultWriteParam.apply { compressionMode = ImageWriteParam.MODE_EXPLICIT }
    private val output = ByteArrayOutputStream()
    private var compression = 0.76f
    private var dropped = 0

    fun jpeg(bgra: ByteBuffer, width: Int, height: Int, stride: Int): ByteArray? {
        val source = bgra.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer()
        val offset = (quality.height - height) / 2 * quality.width + (quality.width - width) / 2
        if (width != quality.width || height != quality.height) pixels.fill(0)
        for (row in 0 until height) source.get(row * (stride / 4), pixels, offset + row * quality.width, width)
        repeat(3) {
            output.reset()
            params.compressionQuality = compression
            MemoryCacheImageOutputStream(output).use {
                writer.output = it
                writer.write(null, IIOImage(image, null, null), params)
            }
            val size = output.size()
            // 用上一帧的大小调整压缩质量，复杂画面避免每帧重复编码。
            compression = when {
                size > LivePacket.MAX_VIDEO -> (compression * 0.45f).coerceAtLeast(0.08f)
                size > 110000 -> (compression - 0.05f).coerceAtLeast(0.12f)
                size < 80000 -> (compression + 0.02f).coerceAtMost(0.76f)
                else -> compression
            }
            if (size <= LivePacket.MAX_VIDEO) {
                dropped = 0
                return output.toByteArray()
            }
        }
        if (++dropped >= 12) throw FrameTooLarge()
        return null
    }

    override fun close() = writer.dispose()
}
