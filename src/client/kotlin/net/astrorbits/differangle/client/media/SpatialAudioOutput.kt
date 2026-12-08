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
    private var previousRequest: MediaRequest? = null
    private var previousGain = 0f
    private var previousRoutes = emptyList<Pair<AudioEmitter, ALEngine.Mix>>()
    private var previousSinks = emptyList<ALEngine.Sink>()
    private var allocationFailed = false
    private var lastAllocationFailure = 0L

    fun update(request: MediaRequest, categoryGain: Float = 1f) = synchronized(engine) {
        if (engine.released()) return@synchronized
        val previous = previousRequest
        val routesChanged = previous == null || previous.speakers != request.speakers ||
            (request.speakers.isEmpty() && (previous.x != request.x || previous.y != request.y || previous.z != request.z))
        val attenuationChanged = previous?.config?.attenuation != request.config.attenuation
        val distanceChanged = previous?.config?.audibleDistance != request.config.audibleDistance
        val gain = request.config.volume * categoryGain
        val gainChanged = gain != previousGain
        val sinks = engine.sinks()
        val appliedSinks = previousSinks
        val retryDue = allocationFailed && System.nanoTime() - lastAllocationFailure >= ALLOCATION_RETRY_NANOS
        if (!routesChanged && !attenuationChanged && !distanceChanged && !gainChanged &&
            sinks === appliedSinks && !retryDue) return@synchronized

        val routes = if (routesChanged) routes(request) else previousRoutes
        val attenuation = if (request.config.attenuation == AudioAttenuation.NONE) AL_NONE else LINEAR_DISTANCE_CLAMPED
        previousSinks = emptyList() // Reapply source settings on retry if a sink operation fails midway.
        // The primary source drives the decoder clock even when every bound speaker is unavailable.
        for (index in sinks.lastIndex downTo routes.size.coerceAtLeast(1)) sinks[index].release()
        if (routes.isEmpty() && (previousRoutes.isNotEmpty() || sinks.first() !== appliedSinks.firstOrNull())) {
            alSourcef(engine.source(), AL_GAIN, 0f)
        }
        for ((index, route) in routes.withIndex()) {
            val (emitter, mix) = route
            val sink = sinks.getOrNull(index) ?: addSink(index, mix) ?: break
            if (sink.mix() != mix) sink.mix(mix)
            val source = sink.source()
            val oldEmitter = if (sink === appliedSinks.getOrNull(index)) previousRoutes.getOrNull(index)?.first else null
            if (oldEmitter == null) {
                alSourcei(source, AL_SOURCE_RELATIVE, AL_FALSE)
                alSourcef(source, AL_REFERENCE_DISTANCE, 0f)
                alSourcef(source, AL_ROLLOFF_FACTOR, 1f)
                // OpenAL Soft clamps gain after distance attenuation to this source's limit.
                alSourcef(source, AL_MAX_GAIN, MediaConfig.MAX_VOLUME)
            }
            if (oldEmitter == null || oldEmitter.x != emitter.x || oldEmitter.y != emitter.y || oldEmitter.z != emitter.z) {
                alSource3f(source, AL_POSITION, emitter.x.toFloat(), emitter.y.toFloat(), emitter.z.toFloat())
            }
            if (oldEmitter == null || attenuationChanged) alSourcei(source, SOURCE_DISTANCE_MODEL, attenuation)
            if (oldEmitter == null || distanceChanged) alSourcef(source, AL_MAX_DISTANCE, request.config.audibleDistance)
            if (oldEmitter == null || gainChanged) alSourcef(source, AL_GAIN, gain)
        }
        previousRequest = request.copy(speakers = request.speakers.toList())
        previousGain = gain
        previousRoutes = routes
        previousSinks = engine.sinks()
        if (previousSinks.size >= routes.size) allocationFailed = false
    }

    private fun routes(request: MediaRequest): List<Pair<AudioEmitter, ALEngine.Mix>> {
        val emitters = request.speakers.ifEmpty { listOf(AudioEmitter(request.x, request.y, request.z)) }
        return emitters.mapIndexedNotNull { index, emitter ->
            if (!emitter.available) null
            else emitter to when (emitter.channel ?: SpeakerChannel.legacy(index, emitters.size)) {
                SpeakerChannel.LEFT -> ALEngine.Mix.LEFT
                SpeakerChannel.RIGHT -> ALEngine.Mix.RIGHT
                SpeakerChannel.ALL -> ALEngine.Mix.MONO
            }
        }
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
