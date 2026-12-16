package net.astrorbits.differangle.client.media

import com.mojang.blaze3d.platform.NativeImage
import net.astrorbits.differangle.client.world.WorldClient
import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveFrameAssembler
import net.astrorbits.differangle.media.LiveQuality
import net.astrorbits.differangle.media.MediaFit
import net.astrorbits.differangle.media.MediaRequest
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.gui.screens.Screen
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.sounds.SoundSource
import org.slf4j.LoggerFactory
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.CompletableFuture
import javax.imageio.ImageIO
import javax.imageio.stream.MemoryCacheImageInputStream

object LiveClient {
    var openStudio: ((ScreenBlockEntity, Screen) -> Unit)? = null
    var publishing: UUID? = null
    var publishingScreen: UUID? = null
    var monitorOriginal = true
    var rejected: ((UUID) -> Unit)? = null
    private val streams = mutableMapOf<String, Stream>()
    private val audio = FabricLoader.getInstance().isModLoaded("watermedia")
    private val logger = LoggerFactory.getLogger("Differangle")

    fun initialize() {
        ClientPlayNetworking.registerGlobalReceiver(LivePacket.TYPE) { packet, _ ->
            if (!packet.valid()) return@registerGlobalReceiver
            val id = packet.screen.toString()
            val previous = streams[id]
            if (packet.end) {
                if (packet.session == publishing) rejected?.invoke(packet.session)
                if (previous?.session == packet.session) streams.remove(id)?.close()
                return@registerGlobalReceiver
            }
            val block = WorldClient.blocks.firstOrNull { it.screenUuid == packet.screen && it.blockPos == packet.pos }
            if (block == null || !block.config.enabled) return@registerGlobalReceiver
            if (previous != null && previous.session != packet.session) streams.remove(id)?.close()
            val stream = streams.getOrPut(id) { Stream(packet.session) }
            stream.receive(packet)
        }
    }

    fun sync(requests: Map<String, MediaRequest>) {
        streams.entries.removeIf { (id, stream) ->
            val request = requests[id]
            if (request == null || System.nanoTime() - stream.lastPacket > 3_000_000_000L) {
                stream.close()
                true
            } else {
                stream.tick(request)
                false
            }
        }
    }

    fun isLive(screen: UUID) = screen == publishingScreen || streams.containsKey(screen.toString())
    fun hasVideo(id: String) = streams[id]?.texture != null
    fun fit(id: String) = streams[id]?.fit
    fun texture(id: String) = streams[id]?.texture?.textureView
    fun audioSource(id: String) = streams[id]?.output?.engine?.source()
    fun stopAudio() { streams.values.forEach { it.stopAudio() } }
    fun clear() {
        streams.values.forEach { it.close() }
        streams.clear()
    }

    private class Stream(val session: UUID) {
        private val localPublisher = session == publishing
        var lastPacket = System.nanoTime()
        var texture: DynamicTexture? = null
        var fit = MediaFit.STRETCH
        private val assembler = LiveFrameAssembler()
        private var decoding: CompletableFuture<Frame?>? = null
        private val pcm = ByteBuffer.allocateDirect(LivePacket.STEREO).order(ByteOrder.LITTLE_ENDIAN)
        private val queue = ArrayDeque<LivePacket>()
        var output: SpatialAudioOutput? = null
            private set
        private var writer: PcmWriter? = null
        private var failed = false

        fun receive(packet: LivePacket) {
            lastPacket = System.nanoTime()
            val frame = assembler.accept(packet)
            if (frame != null && decoding == null) {
                decoding = CompletableFuture.supplyAsync { runCatching { decode(frame) }.getOrNull() }
            }
            if (localPublisher && !monitorOriginal) return
            if (packet.sound.isNotEmpty() || packet.mic.isNotEmpty() && !localPublisher) {
                if (queue.size >= 3) queue.removeFirst()
                queue.addLast(packet)
            }
        }

        fun tick(request: MediaRequest) {
            fit = request.config.fit
            decoding?.takeIf { it.isDone }?.let { job ->
                decoding = null
                job.join()?.let { (quality, pixels) ->
                    val width = quality.width
                    val height = quality.height
                    if (texture?.pixels?.width != width) {
                        texture?.close()
                        texture = null
                    }
                    val target = texture ?: DynamicTexture({ "Differangle Studio" },
                        NativeImage(width, height, false)).also { texture = it }
                    target.pixels.pixelBytes.order(ByteOrder.LITTLE_ENDIAN).asIntBuffer().put(pixels)
                    target.upload()
                }
            }
            if (!audio || !request.config.audioEnabled || failed) {
                queue.clear()
                stopAudio()
                return
            }
            if (queue.isEmpty() && output == null) return
            try {
                val gain = Minecraft.getInstance().options.getFinalSoundSourceVolume(SoundSource.RECORDS)
                val current = output ?: SpatialAudioOutput(4).also { output = it }
                current.update(request, DifferangleClientPlayback.adjustGain(request, gain))
                val sink = writer ?: PcmWriter(current.engine).also { writer = it }
                while (queue.isNotEmpty()) {
                    mix(queue.first(), pcm, !localPublisher)
                    if (!sink.offer(pcm)) break
                    queue.removeFirst()
                }
            } catch (failure: Throwable) {
                failed = true
                stopAudio()
                logger.warn("[studio] failed to play live audio", failure)
            }
        }

        fun stopAudio() {
            queue.clear()
            writer = null
            output?.engine?.release()
            output = null
        }

        fun close() {
            stopAudio()
            texture?.close()
        }
    }

    private fun mix(packet: LivePacket, target: ByteBuffer, includeMic: Boolean) {
        val sound = ByteBuffer.wrap(packet.sound).order(ByteOrder.LITTLE_ENDIAN)
        val mic = ByteBuffer.wrap(packet.mic).order(ByteOrder.LITTLE_ENDIAN)
        target.clear()
        repeat(LivePacket.STEREO / 4) {
            val voice = if (includeMic && mic.hasRemaining()) mic.short.toInt() else 0
            repeat(2) {
                val sample = if (sound.hasRemaining()) sound.short.toInt() else 0
                target.putShort((sample + voice).coerceIn(-32768, 32767).toShort())
            }
        }
        target.flip()
    }

    private data class Frame(val quality: LiveQuality, val pixels: IntArray)

    private fun decode(frame: ByteArray): Frame? {
        val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
        try {
            MemoryCacheImageInputStream(frame.inputStream()).use {
                reader.setInput(it, true, true)
                val quality = LiveQuality.entries.firstOrNull {
                    reader.getWidth(0) == it.width && reader.getHeight(0) == it.height
                } ?: return null
                val image = reader.read(0)
                // 纹理的原点在左下角。解码线程完成翻转和 ARGB 到 ABGR 的转换。
                val pixels = IntArray(image.width * image.height)
                image.getRGB(0, 0, image.width, image.height, pixels, pixels.size - image.width, -image.width)
                for (i in pixels.indices) {
                    val p = pixels[i]
                    pixels[i] = (p and 0xff00ff00.toInt()) or ((p and 255) shl 16) or ((p ushr 16) and 255)
                }
                return Frame(quality, pixels)
            }
        } finally {
            reader.dispose()
        }
    }
}
