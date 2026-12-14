package net.astrorbits.differangle.client.media

import net.astrorbits.differangle.media.AudioEmitter
import net.astrorbits.differangle.media.SpeakerChannel
import org.lwjgl.openal.AL10.*
import org.slf4j.LoggerFactory
import org.watermedia.api.player.ALEngine
import org.watermedia.api.player.PcmTap
import org.watermedia.api.player.PlayerAPI
import org.watermedia.api.player.SFXEngine
import org.watermedia.api.util.SampleType
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * 一条连续的立体声声音流，从一组音箱播出；一只音箱都没有时从给定的一点播出，左右声道合成一路。
 *
 * 调用方按播放的先后把 48 kHz 立体声 16 位的 PCM 一块一块送进来，引擎按送进来的先后排队播出，中间隔了多久都不改变
 * 先后。[offer] 返回 false 表示引擎的缓冲满了，这一块没排进去，调用方留着下次再送。
 *
 * 声道沿用音箱自己的绑定：左声道音箱只放左声道，右声道只放右声道，全声道放左右合一的单声道；没绑声道的按「两只时
 * 左右各一、其余全声道」的旧规则分。可听距离和音量由调用方给，不经过画面配置，所以能超过画面自带声音 256 格的上限。
 * 距离衰减和画面自带的声音一样：离音箱越远越轻，到可听距离处听不到。
 *
 * 每个调用都要求调用线程上有 OpenAL 上下文。本类的方法是串行化的，几个线程同时调也不会一起碰引擎；不过声音永远按排进来的先后
 * 播出，要按先后出声的块得由同一条线程按顺序送。引擎建不出来时构造会抛异常。
 */
class SpeakerStream(bufferCount: Int = ALEngine.DEFAULT_BUFFER_COUNT) {
    val engine: ALEngine = PlayerAPI.alEngine(bufferCount, true)

    private var previousRoutes: List<Route> = emptyList()
    private var previousSinks: List<ALEngine.Sink> = emptyList()
    private var previousGain = Float.NaN
    private var previousDistance = Float.NaN
    private val writer = PcmWriter(engine)
    private var buffer: ByteBuffer? = null

    /**
     * 设定从哪些音箱播出，以及能听多远、多响。重复设置相同的值不会再碰 OpenAL。
     *
     * @param emitters 音箱；可用的音箱一只都没有时从 [fallback] 这一点播出
     * @param distance 可听距离，格；超出后听不到
     * @param gain 音量倍率
     */
    @Synchronized
    fun route(emitters: List<AudioEmitter>, fallback: AudioEmitter, distance: Float, gain: Float) = synchronized(engine) {
        if (engine.released()) return@synchronized
        val sources = emitters.filter { it.available }.ifEmpty { listOf(fallback) }
        val wanted = sources.mapIndexed { index, emitter ->
            Route(emitter, mixOf(emitter.channel ?: SpeakerChannel.legacy(index, sources.size)))
        }
        val sinks = engine.sinks()
        // 主声源负责驱动时间轴，一直留着；排在后面的多余音箱收掉
        for (index in sinks.lastIndex downTo wanted.size.coerceAtLeast(1)) sinks[index].release()
        val applied = previousSinks
        val distanceChanged = distance != previousDistance
        val gainChanged = gain != previousGain
        for ((index, route) in wanted.withIndex()) {
            val sink = engine.sinks().getOrNull(index) ?: addSink(route.mix) ?: break
            if (sink.mix() != route.mix) sink.mix(route.mix)
            val source = sink.source()
            val oldEmitter = if (sink === applied.getOrNull(index)) previousRoutes.getOrNull(index)?.emitter else null
            if (oldEmitter == null) {
                alSourcei(source, AL_SOURCE_RELATIVE, AL_FALSE)
                alSourcef(source, AL_REFERENCE_DISTANCE, 0f)
                alSourcef(source, AL_ROLLOFF_FACTOR, 1f)
                // OpenAL Soft 把距离衰减之后的增益夹到这个声源的上限
                alSourcef(source, AL_MAX_GAIN, MAX_GAIN)
                alSourcei(source, SOURCE_DISTANCE_MODEL, LINEAR_DISTANCE_CLAMPED)
                alSource3f(source, AL_POSITION, route.emitter.x.toFloat(), route.emitter.y.toFloat(), route.emitter.z.toFloat())
            } else if (oldEmitter != route.emitter) {
                alSource3f(source, AL_POSITION, route.emitter.x.toFloat(), route.emitter.y.toFloat(), route.emitter.z.toFloat())
            }
            if (oldEmitter == null || distanceChanged) alSourcef(source, AL_MAX_DISTANCE, distance)
            if (oldEmitter == null || gainChanged) alSourcef(source, AL_GAIN, gain)
        }
        previousRoutes = wanted
        previousSinks = engine.sinks()
        previousDistance = distance
        previousGain = gain
    }

    /**
     * 送一块 PCM 进播放队列。
     *
     * @param pcm 48 kHz 立体声 16 位交错采样
     * @return 排进去了为 true；引擎的缓冲满了、已经释放、数组是空的或采样数为奇数时为 false，这一块没有被排进去
     */
    @Synchronized
    fun offer(pcm: ShortArray): Boolean {
        if (engine.released() || pcm.isEmpty() || pcm.size % 2 != 0) return false
        val direct = buffer?.takeIf { it.capacity() >= pcm.size * 2 }
            ?: ByteBuffer.allocateDirect(pcm.size * 2).order(ByteOrder.nativeOrder()).also { buffer = it }
        direct.clear()
        for (sample in pcm) direct.putShort(sample)
        direct.flip()
        return writer.offer(direct)
    }

    /** 丢掉排进去还没播出的部分，正在播的那一块也一起停掉；之后再排进一块时接着播。 */
    @Synchronized
    fun clear() {
        if (engine.released()) return
        runCatching { call(engine, "flush") }
    }

    /** 放掉引擎。之后每次调用都不做事。 */
    @Synchronized
    fun release() {
        runCatching { engine.release() }
    }

    private fun addSink(mix: ALEngine.Mix): ALEngine.Sink? = try {
        engine.addSink(mix)
    } catch (failure: IllegalStateException) {
        if (engine.sinks().size <= 1) LOGGER.warn("[audio] could not allocate a speaker source", failure)
        null
    }

    private class Route(val emitter: AudioEmitter, val mix: ALEngine.Mix)

    private companion object {
        val LOGGER = LoggerFactory.getLogger("Differangle")
        /** 画面音量上限和调用方给的音量倍率上限相乘。 */
        const val MAX_GAIN = 16f
        const val SOURCE_DISTANCE_MODEL = 0xD000
        const val LINEAR_DISTANCE_CLAMPED = 0xD003

        fun mixOf(channel: SpeakerChannel): ALEngine.Mix = when (channel) {
            SpeakerChannel.LEFT -> ALEngine.Mix.LEFT
            SpeakerChannel.RIGHT -> ALEngine.Mix.RIGHT
            SpeakerChannel.ALL -> ALEngine.Mix.MONO
        }
    }
}

/** 调引擎里只给自己人用的方法。按名字和参数个数找，参数类型要和引擎里的声明对得上。 */
private fun call(engine: SFXEngine, name: String, vararg args: Any?): Any? {
    val method = SFXEngine::class.java.declaredMethods.single { it.name == name && it.parameterCount == args.size }
    method.isAccessible = true
    return method.invoke(engine, *args)
}

internal class PcmWriter(private val engine: SFXEngine) {
    private var formatted = false

    fun offer(pcm: ByteBuffer): Boolean {
        if (!formatted) {
            check(call(engine, "format", SampleType.S16, 2, 48000) == true) { "Unsupported live audio format" }
            formatted = true
        }
        if (call(engine, "upload", pcm, PcmTap.UNKNOWN_POSITION) != true) return false
        call(engine, "play")
        return true
    }
}
