package net.astrorbits.differangle.client.media

import net.astrorbits.differangle.media.AudioEmitter
import net.astrorbits.differangle.media.MediaConfig
import net.astrorbits.differangle.media.MediaRequest
import org.watermedia.api.player.SFXEngine
import org.watermedia.api.util.SampleType
import java.nio.ByteBuffer
import java.util.UUID

/**
 * 在客户端线程向音响提交交错立体声 PCM。
 * 没有音响坐标或无法初始化 WaterMedia 时返回 false，调用方可使用原有位置语音。
 */
object SpeakerVoice {
    private val outputs = HashMap<UUID, SpatialAudioOutput>()

    fun submit(id: UUID, interleavedStereoPcm: ByteBuffer, speakers: List<AudioEmitter>): Boolean {
        if (speakers.isEmpty() || !interleavedStereoPcm.hasRemaining()) return false
        val output = try {
            outputs.getOrPut(id) { SpatialAudioOutput() }
        } catch (_: Throwable) {
            return false
        }
        val request = MediaRequest(
            MediaConfig(audioEnabled = true, volume = 1f, audibleDistance = 48f),
            speakers = speakers,
        )
        output.update(request)
        val engine = output.engine
        if (engine.released()) return false
        call(engine, "format", SampleType.S16, 2, 48_000)
        val queued = call(engine, "upload", interleavedStereoPcm) as? Boolean ?: false
        if (queued) call(engine, "play")
        return true
    }

    fun stop(id: UUID) {
        val output = outputs.remove(id) ?: return
        runCatching { call(output.engine, "flush") }
        runCatching { output.engine.release() }
    }

    fun stopAll() {
        outputs.keys.toList().forEach(::stop)
    }

    private fun call(engine: SFXEngine, name: String, vararg args: Any?): Any? {
        val method = SFXEngine::class.java.declaredMethods.single {
            it.name == name && it.parameterCount == args.size
        }
        method.isAccessible = true
        return method.invoke(engine, *args)
    }
}
