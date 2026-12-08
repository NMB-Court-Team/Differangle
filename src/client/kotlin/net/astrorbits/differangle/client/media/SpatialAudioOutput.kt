package net.astrorbits.differangle.client.media

import net.astrorbits.differangle.media.AudioAttenuation
import net.astrorbits.differangle.media.AudioEmitter
import net.astrorbits.differangle.media.MediaConfig
import net.astrorbits.differangle.media.MediaRequest
import net.astrorbits.differangle.media.SpeakerChannel
import org.lwjgl.openal.AL10.*
import org.slf4j.LoggerFactory
import org.watermedia.api.player.ALEngine
import org.watermedia.api.player.PlayerAPI

class SpatialAudioOutput(bufferCount: Int = ALEngine.DEFAULT_BUFFER_COUNT) {
    val engine: ALEngine = PlayerAPI.alEngine(bufferCount, true)
    private var allocationFailed = false
    private var lastAllocationFailure = 0L

    fun update(request: MediaRequest, categoryGain: Float = 1f) = synchronized(engine) {
        if (engine.released()) return@synchronized
        val emitters = request.speakers.ifEmpty { listOf(AudioEmitter(request.x, request.y, request.z)) }
        val active = emitters.mapIndexedNotNull { index, emitter ->
            if (!emitter.available) null
            else emitter to when (emitter.channel ?: SpeakerChannel.legacy(index, emitters.size)) {
                SpeakerChannel.LEFT -> ALEngine.Mix.LEFT
                SpeakerChannel.RIGHT -> ALEngine.Mix.RIGHT
                SpeakerChannel.ALL -> ALEngine.Mix.MONO
            }
        }
        val attenuation = if (request.config.attenuation == AudioAttenuation.NONE) AL_NONE else LINEAR_DISTANCE_CLAMPED
        val gain = request.config.volume * categoryGain
        val sinks = engine.sinks()
        // The primary source drives the decoder clock even when every bound speaker is unavailable.
        sinks.drop(active.size.coerceAtLeast(1)).forEach { it.release() }
        if (active.isEmpty()) alSourcef(engine.source(), AL_GAIN, 0f)
        for ((index, route) in active.withIndex()) {
            val (emitter, mix) = route
            val sink = sinks.getOrNull(index) ?: addSink(index, mix) ?: break
            sink.mix(mix)
            val source = sink.source()
            alSourcei(source, AL_SOURCE_RELATIVE, AL_FALSE)
            alSource3f(source, AL_POSITION, emitter.x.toFloat(), emitter.y.toFloat(), emitter.z.toFloat())
            alSourcei(source, SOURCE_DISTANCE_MODEL, attenuation)
            alSourcef(source, AL_REFERENCE_DISTANCE, 0f)
            alSourcef(source, AL_MAX_DISTANCE, request.config.audibleDistance)
            alSourcef(source, AL_ROLLOFF_FACTOR, 1f)
            // OpenAL Soft clamps gain after distance attenuation to this source's limit.
            alSourcef(source, AL_MAX_GAIN, MediaConfig.MAX_VOLUME)
            alSourcef(source, AL_GAIN, gain)
        }
        if (engine.sinks().size >= active.size) allocationFailed = false
    }

    private fun addSink(index: Int, mix: ALEngine.Mix): ALEngine.Sink? {
        val now = System.nanoTime()
        if (allocationFailed && now - lastAllocationFailure < ALLOCATION_RETRY_NANOS) return null
        return try {
            engine.addSink(mix)
        } catch (failure: IllegalStateException) {
            if (engine.sinks().size > index) throw failure
            if (!allocationFailed) LOGGER.warn("[audio] could not allocate a speaker source", failure)
            allocationFailed = true
            lastAllocationFailure = now
            null
        }
    }

    private companion object {
        val LOGGER = LoggerFactory.getLogger("Differangle")
        const val ALLOCATION_RETRY_NANOS = 1_000_000_000L
        const val SOURCE_DISTANCE_MODEL = 0xD000
        const val LINEAR_DISTANCE_CLAMPED = 0xD003
    }
}
