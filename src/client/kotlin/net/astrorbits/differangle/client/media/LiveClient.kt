package net.astrorbits.differangle.client.media

import com.mojang.blaze3d.platform.NativeImage
import net.astrorbits.differangle.client.world.WorldClient
import net.astrorbits.differangle.media.LivePacket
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

    fun hasVideo(id: String) = streams[id]?.texture != null
    fun texture(id: String) = streams[id]?.texture?.textureView
    fun stopAudio() { streams.values.forEach { it.stopAudio() } }
    fun clear() {
        streams.values.forEach { it.close() }
        streams.clear()
    }

    private class Stream(val session: UUID) {
        var lastPacket = System.nanoTime()
        var texture: DynamicTexture? = null
        private var decoding: CompletableFuture<IntArray?>? = null
        private val pcm = ByteBuffer.allocateDirect(LivePacket.STEREO).order(ByteOrder.LITTLE_ENDIAN)
        private val queue = ArrayDeque<LivePacket>()
        private var playing = false
        private var failed = false

        fun receive(packet: LivePacket) {
            lastPacket = System.nanoTime()
            if (packet.video.isNotEmpty() && decoding == null) {
                decoding = CompletableFuture.supplyAsync { runCatching { decode(packet.video) }.getOrNull() }
            }
            if (packet.sound.isNotEmpty() || packet.mic.isNotEmpty() && session != publishing) {
                if (queue.size >= 3) queue.removeFirst()
                queue.addLast(packet)
            }
        }

        fun tick(request: MediaRequest) {
            decoding?.takeIf { it.isDone }?.let { job ->
                decoding = null
                job.join()?.let { pixels ->
                    val target = texture ?: DynamicTexture({ "Differangle Studio" },
                        NativeImage(LivePacket.WIDTH, LivePacket.HEIGHT, false)).also { texture = it }
                    pixels.forEachIndexed { index, pixel ->
                        target.pixels.setPixel(index % LivePacket.WIDTH, LivePacket.HEIGHT - 1 - index / LivePacket.WIDTH, pixel)
                    }
                    target.upload()
                }
            }
            if (!audio || !request.config.audioEnabled || failed) {
                queue.clear()
                stopAudio()
                return
            }
            val gain = Minecraft.getInstance().options.getFinalSoundSourceVolume(SoundSource.RECORDS)
            while (queue.isNotEmpty()) {
                val packet = queue.removeFirst()
                mix(packet, pcm, session != publishing)
                try {
                    playing = true
                    if (!SpeakerVoice.submit(session, pcm, request, gain)) error("Could not start live audio")
                } catch (failure: Throwable) {
                    failed = true
                    stopAudio()
                    logger.warn("[studio] failed to play live audio", failure)
                    return
                }
            }
        }

        fun stopAudio() {
            if (playing) runCatching { SpeakerVoice.stop(session) }
            playing = false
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

    private fun decode(frame: ByteArray): IntArray? {
        val reader = ImageIO.getImageReadersByFormatName("JPEG").next()
        try {
            MemoryCacheImageInputStream(frame.inputStream()).use {
                reader.setInput(it, true, true)
                if (reader.getWidth(0) != LivePacket.WIDTH || reader.getHeight(0) != LivePacket.HEIGHT) return null
                val image = reader.read(0)
                return image.getRGB(0, 0, image.width, image.height, null, 0, image.width)
            }
        } finally {
            reader.dispose()
        }
    }
}
