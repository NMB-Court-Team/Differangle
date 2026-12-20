package net.astrorbits.differangle.studio

import net.astrorbits.differangle.client.media.PcmNormalizer
import net.astrorbits.differangle.client.media.WaterMediaBackend
import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveQuality
import org.watermedia.api.codecs.CodecsAPI
import org.watermedia.api.util.HttpHeaders
import org.watermedia.api.util.MediaType
import org.watermedia.api.util.PixelFormat
import org.watermedia.api.util.SampleType
import org.watermedia.internal.ffmpeg.*
import java.io.File
import java.net.URI
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Path
import kotlin.math.roundToInt

// 直接消费解码帧，文件进度由发送端控制，主播只听服务端回传的空间音频。
internal class WaterMediaFile(private val file: File, private val quality: LiveQuality) : DecoderHost {
    @Volatile private var ready = false
    @Volatile private var failure: Throwable? = null
    private var sampleRate = 0
    private val normalizer = PcmNormalizer()
    private var samples = ShortArray(0)
    private var sampleStart = 0L

    override fun cached(uri: URI): Path = file.toPath()
    override fun duration(duration: Long) {}
    override fun opened(decoder: Decoder) { ready = true }
    override fun failed(cause: Throwable) { failure = cause }
    override fun audio(type: SampleType?, channels: Int, rate: Int): Types.Pcm {
        sampleRate = rate
        return Types.Pcm(SampleType.S16, 2)
    }

    fun read(encode: StudioFrames, onAudioTrack: (Boolean) -> Unit, send: (StudioFrame) -> Unit) {
        // 拒绝播放列表和脚本，避免解码器跟随文件中引用的其他资源。
        val header = file.inputStream().use { it.readNBytes(4096) }
        require(CodecsAPI.sniff(ByteBuffer.wrap(header)) == MediaType.VIDEO) { "Unsupported video container" }
        WaterMediaBackend.ensureSoftwareDecoding()
        val backend = Backend.get()
        val audio = Types.AudioChoice(emptyList(), Types.AudioChoice.AUTO, -1, null)
        backend.decoder("Studio", file.toURI(), HttpHeaders(), true, audio, this).use { decoder ->
            decoder.start()
            await { ready }
            check(decoder.video()) { "File has no decodable video track" }
            onAudioTrack(decoder.audio())
            backend.scaler().use { scaler ->
                var time = 0L
                val frames = decoder.videoFrames()
                var index = 0L
                var seenVideo = false
                while (!Thread.currentThread().isInterrupted) {
                    val pcm = readAudio(decoder, time)
                    var jpeg: ByteArray? = null
                    var second: ByteArray? = null
                    // 每段音频覆盖 50 ms，30 FPS 时交替采样两帧和一帧。
                    while (index * 1000 < (time + 50) * quality.fps) {
                        val target = (index++ * 1000 + quality.fps / 2) / quality.fps
                        await { !frames.empty() || !decoder.videoComing() }
                        while (true) {
                            val frame = frames.peek() ?: break
                            if (frame.ptsMs() > target) break
                            if ((frames.peekNext()?.ptsMs() ?: Long.MAX_VALUE) > target) {
                                val scale = minOf(quality.width.toDouble() / frame.width(), quality.height.toDouble() / frame.height())
                                val w = (frame.width() * scale).roundToInt().coerceAtLeast(1)
                                val h = (frame.height() * scale).roundToInt().coerceAtLeast(1)
                                val pixels = checkNotNull(scaler.prepare(frame, w, h) { format, bits ->
                                    format == PixelFormat.BGRA && bits == 8
                                }) { "Failed to convert video frame" }
                                val bytes = encode.jpeg(pixels.plane(0), w, h, pixels.lineSize(0))
                                if (jpeg == null) jpeg = bytes else second = bytes
                                seenVideo = true
                            }
                            frames.next()
                        }
                    }
                    failure?.let { throw IllegalStateException("WaterMedia decoding failed", it) }
                    if (decoder.ended() && frames.empty() && decoder.audioFrames().empty() &&
                        sampleStart + samples.size <= time * 96 && pcm == null && jpeg == null) break
                    send(StudioFrame(jpeg, pcm, second))
                    time += 50
                }
                check(seenVideo) { "WaterMedia produced no video frames" }
            }
        }
    }

    private fun readAudio(decoder: Decoder, time: Long): ByteArray? {
        if (!decoder.audio()) return null
        val frames = decoder.audioFrames()
        val start = time * 96 // 48 kHz 双声道，每毫秒 96 个采样值。
        val end = start + LivePacket.STEREO / 2
        var position = start
        var result: ByteBuffer? = null
        while (position < end) {
            if (sampleStart + samples.size <= position) {
                await { !frames.empty() || !decoder.audioComing() }
                val frame = frames.peek() ?: break
                val expected = sampleStart + samples.size
                val timestamp = frame.ptsMs() * 96
                // 时间戳只精确到毫秒，连续帧按采样数拼接，跳跃时保留空白。
                sampleStart = if (kotlin.math.abs(timestamp - expected) <= 96) expected else timestamp
                samples = normalizer.normalize(frame.samples(), 2, sampleRate, SampleType.S16)
                frames.next()
                continue
            }
            position = maxOf(position, sampleStart)
            if (position >= end) break
            val count = (minOf(end, sampleStart + samples.size) - position).toInt()
            if (result == null) result = ByteBuffer.allocate(LivePacket.STEREO).order(ByteOrder.LITTLE_ENDIAN)
            result.asShortBuffer().put((position - start).toInt(), samples, (position - sampleStart).toInt(), count)
            position += count
        }
        return result?.array()
    }

    private inline fun await(condition: () -> Boolean) {
        val deadline = System.nanoTime() + 10_000_000_000L
        while (!condition()) {
            failure?.let { throw IllegalStateException("WaterMedia decoding failed", it) }
            check(System.nanoTime() < deadline) { "WaterMedia decoder timed out" }
            Thread.sleep(2)
        }
    }
}
