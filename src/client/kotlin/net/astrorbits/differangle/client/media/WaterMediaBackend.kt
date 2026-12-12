package net.astrorbits.differangle.client.media

import com.mojang.blaze3d.platform.NativeImage
import com.mojang.blaze3d.systems.RenderSystem
import com.mojang.blaze3d.textures.GpuTextureView
import net.astrorbits.differangle.camera.Resolution
import net.astrorbits.differangle.media.MediaBackend
import net.astrorbits.differangle.media.MediaConfig
import net.astrorbits.differangle.media.MediaNetworkPolicy
import net.astrorbits.differangle.media.MediaRequest
import net.astrorbits.differangle.media.MediaSession
import net.astrorbits.differangle.media.MediaSourceType
import net.astrorbits.differangle.media.MediaUrls
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.Minecraft
import net.minecraft.client.renderer.texture.DynamicTexture
import net.minecraft.sounds.SoundSource
import org.slf4j.LoggerFactory
import org.watermedia.WaterMediaConfig
import org.watermedia.api.codecs.CodecsAPI
import org.watermedia.api.player.AWTEngine
import org.watermedia.api.player.MRL
import org.watermedia.api.player.MediaPlayer
import org.watermedia.api.player.PlayerAPI
import org.watermedia.api.util.MediaQuality
import java.awt.image.BufferedImage
import java.awt.image.DataBufferInt
import java.net.InetAddress
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.roundToLong

/** Cross-platform WaterMedia adapter. Software frames keep the Minecraft GPU backend abstract. */
class WaterMediaBackend : MediaBackend {
    override fun open(request: MediaRequest): MediaSession {
        require(request.config.sourceType.isVideo)
        return WaterMediaSession(request) {
            ensureSoftwareDecoding()
            val uri = MediaUrls.requireHttp(request.config.sourceUrl)
            MediaNetworkPolicy.requirePublic(InetAddress.getAllByName(uri.host).asIterable())
            PlayerAPI.mrl(uri)
        }
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger("Differangle")
        @Volatile private var softwareDecodingConfigured = false

        @Synchronized
        private fun ensureSoftwareDecoding() {
            if (softwareDecodingConfigured) return
            softwareDecodingConfigured = true
            if (WaterMediaConfig.codecs.ffmpeg.hardwareAccel) {
                WaterMediaConfig.codecs.ffmpeg.hardwareAccel = false
                LOGGER.warn(
                    "Disabled WaterMedia hardware video decoding because its CUDA path stops " +
                        "releasing frames after approximately 33,520 decoded frames",
                )
            }
        }
    }
}

private class WaterMediaSession(
    initialRequest: MediaRequest,
    private val resolveMrl: () -> MRL,
) : TextureMediaSession {
    private var mrl: MRL? = null
    @Volatile override var request: MediaRequest = initialRequest
        private set
    private val frameLock = Any()
    private var pendingPixels = IntArray(0)
    private var pendingWidth = 0
    private var pendingHeight = 0
    private var sourceResolution: Resolution? = null
    private var hasPendingFrame = false
    private var player: MediaPlayer? = null
    private var texture: DynamicTexture? = null
    private var attempted = false
    @Volatile private var audioOutput: SpatialAudioOutput? = null
    private var synchronizationTicks = 0
    @Volatile private var playerGeneration = 0
    private var playerStartedNanos = 0L
    private var observedPlayerTime = -1L
    private var observedPlayerTimeNanos = 0L
    private var recoveryCount = 0
    private var pendingSeek = false
    private var seekTokens = IntArray(0)
    /** 服务端时间轴的每一次变化和它到本机时的游戏刻，用来回答「延后量之前那一刻，时间轴在哪」。 */
    private val timeline = ArrayDeque<TimelineMoment>()
    /** 这块画面比服务端时间轴晚多少毫秒，每次请求变化和每个客户端刻重新问一次。 */
    private var timelineDelay = 0L
    private var effectiveMoment: TimelineMoment? = null
    private var effectivePlaying = false
    @Volatile private var effectiveConfig: MediaConfig = initialRequest.config
    /** 延后的时间轴走到了「已经结束」。没有延后时和配置里的 finished 同时成立。 */
    @Volatile private var endedByTimeline = false
    private var localEnded = false
    private var resolvedDurationMillis = 0L
    override val playbackDurationMillis get() = config.durationMillis.takeIf { it > 0L } ?: resolvedDurationMillis
    override val playbackEnded get() = endedByTimeline || localEnded
    @Volatile private var lastCapturedFrameNanos = 0L
    @Volatile private var frameCallbackFailureLogged = false
    @Volatile private var closed = false
    @Volatile override var failure: String? = null
        private set

    @Synchronized
    override fun update(request: MediaRequest): Boolean {
        if (closed) return false
        val previous = this.request
        val old = previous.config
        val next = request.config
        val timelineChanged = old.positionSeconds != next.positionSeconds ||
            old.positionGameTime != next.positionGameTime
        if (old.sourceType != next.sourceType || old.sourceUrl != next.sourceUrl ||
            old.audioEnabled != next.audioEnabled) return false

        this.request = request
        timelineDelay = DifferangleClientPlayback.delayMillis(request)
        // finished 是由 playing、位置和时长算出来的，只改时长也会让它翻转，所以它翻了也要落一条
        if (old.playing != next.playing || timelineChanged || old.loop != next.loop || old.finished != next.finished) {
            record(currentGameTime(next), next, timelineChanged || old.loop != next.loop)
        }
        val active = player
        if (localEnded) {
            // 已经放完的会话，等延后的时间轴确实又开始播了才重开
            val wasPlaying = effectivePlaying
            applyTimeline(active, next)
            return !(effectivePlaying && !wasPlaying)
        }
        if (active != null) {
            if (old.maxVideoHeight != next.maxVideoHeight) active.quality(MediaQuality.of(next.maxVideoHeight))
            updateAudio()
        }
        applyTimeline(active, next)
        return true
    }

    override fun tick() {
        if (closed || playbackEnded) return
        pollExternalSeek()
        val active = player
        if (active == null) {
            if (!CodecsAPI.ffmpegLoaded()) {
                val reason = when {
                    CodecsAPI.ffmpegError() -> "WaterMedia failed to initialize FFmpeg. See the WaterMedia startup log."
                    !FabricLoader.getInstance().isModLoaded("watermedia_binaries") -> "WaterMedia Binaries is not installed."
                    WaterMediaConfig.codecs.ffmpeg.disable -> "FFmpeg is disabled in the WaterMedia configuration."
                    else -> "WaterMedia FFmpeg is unavailable. See the WaterMedia startup log."
                }
                fail(IllegalStateException(reason))
                return
            }
            val mrl = mrl ?: resolveMrl().also { this.mrl = it }
            when (mrl.status()) {
                MRL.Status.FETCHING -> Unit
                MRL.Status.LOADED -> if (!attempted) createPlayer(mrl)
                MRL.Status.EXPIRED, MRL.Status.FORGOTTEN -> {
                    attempted = false
                    this.mrl = mrl.reload()
                }
                MRL.Status.ERROR, MRL.Status.BLOCKED -> fail(mrl.exception())
            }
            return
        }
        if (active.error()) fail(IllegalStateException("WaterMedia playback failed"))
        updateSourceResolution(active)
        if (!active.live() && active.duration() > 0L) resolvedDurationMillis = active.duration()
        timelineDelay = DifferangleClientPlayback.delayMillis(request)
        applyTimeline(active, config)
        if (playbackEnded) return
        if (finishIfEnded(active)) return
        updateAudio()
        applyPendingSeek(active)
        monitorVideoFrames(active)
        if (++synchronizationTicks >= SYNCHRONIZATION_INTERVAL_TICKS) {
            synchronizationTicks = 0
            synchronizePlayback(active)
        }
    }

    override fun beforeSoundReload() {
        val active = player ?: return
        if (audioOutput == null || finishIfEnded(active)) return
        releasePlayer()
        attempted = false
        synchronizationTicks = 0
    }

    private fun finishIfEnded(active: MediaPlayer): Boolean {
        if (!effectivePlaying || effectiveConfig.loop || !active.ended() || pendingSeek) return false
        if (resolvedDurationMillis == 0L) resolvedDurationMillis = active.time().coerceAtLeast(0L)
        localEnded = true
        try {
            releasePlayer()
        } finally {
            closeTexture()
        }
        return true
    }

    private fun createPlayer(mrl: MRL) {
        attempted = true
        val generation = ++playerGeneration
        playerStartedNanos = System.nanoTime()
        lastCapturedFrameNanos = 0L
        observedPlayerTime = -1L
        observedPlayerTimeNanos = 0L
        frameCallbackFailureLogged = false
        var output: AWTEngine? = null
        var created: MediaPlayer? = null
        try {
            created = PlayerAPI.player(
                mrl,
                {
                    PlayerAPI.awtEngine {
                        if (generation == playerGeneration && !closed) {
                            try {
                                output?.image()?.let(::capture)
                            } catch (cause: Exception) {
                                if (!frameCallbackFailureLogged) {
                                    frameCallbackFailureLogged = true
                                    LOGGER.warn("Failed to copy a WaterMedia video frame for {}", config.sourceUrl, cause)
                                }
                            }
                        }
                    }.also { output = it }
                },
                { if (config.audioEnabled) SpatialAudioOutput().also { audioOutput = it }.engine else null },
            ) ?: run {
                audioOutput = null
                fail(IllegalStateException("WaterMedia could not create a player"))
                return
            }
            player = created
            val engine = audioOutput?.engine
            if (engine != null) {
                // 归一化器跟着这个播放器走：重采样的余量要跨块接着用，换了播放器就从头开始。
                val normalizer = PcmNormalizer()
                engine.pcmTap { pcm, channels, sampleRate, type, position ->
                    // 取不到排队时长时按 0 上报，不为这一个数丢掉整块音频
                    val queued = runCatching { engine.pendingMillis() }.getOrDefault(0L)
                    MusicTap.dispatch(request, normalizer, pcm, channels, sampleRate, type, queued, position)
                }
            }
            val limit = videoDimensionLimit()
            created.scale(limit, limit)
            sourceResolution = null
            created.quality(MediaQuality.of(config.maxVideoHeight))
            created.repeat(config.loop)
            updateAudio()
            if (effectivePlaying) created.start() else created.startPaused()
            pendingSeek = config.positionSeconds > 0.0 || config.playing
        } catch (cause: Throwable) {
            if (created != null) {
                runCatching(::releasePlayer).onFailure(cause::addSuppressed)
            } else {
                runCatching { output?.release() }.onFailure(cause::addSuppressed)
                runCatching { audioOutput?.engine?.release() }.onFailure(cause::addSuppressed)
            }
            player = null
            audioOutput = null
            fail(cause)
        }
    }

    private fun capture(source: BufferedImage) {
        if (closed) return
        val width = source.width
        val height = source.height
        if (width <= 0 || height <= 0) return
        val pixels = (source.raster.dataBuffer as DataBufferInt).data
        synchronized(frameLock) {
            val size = width * height
            if (pendingPixels.size != size) pendingPixels = IntArray(size)
            val flipVertically = config.sourceType == MediaSourceType.BILIBILI
            for (destinationY in 0 until height) {
                // Bilibili needs Z +180 degrees followed by a horizontal mirror. Combined,
                // those operations are a vertical flip, so reverse rows during the copy.
                val sourceY = if (flipVertically) height - 1 - destinationY else destinationY
                System.arraycopy(pixels, sourceY * width, pendingPixels, destinationY * width, width)
            }
            pendingWidth = width
            pendingHeight = height
            hasPendingFrame = true
            lastCapturedFrameNanos = System.nanoTime()
        }
    }

    private fun videoDimensionLimit() =
        minOf(MAX_VIDEO_DIMENSION, RenderSystem.getDevice().deviceInfo.limits().maxTextureSize())

    private fun updateSourceResolution(active: MediaPlayer) {
        val width = active.sourceWidth()
        val height = active.sourceHeight()
        if (width <= 0 || height <= 0 || sourceResolution?.let { it.width == width && it.height == height } == true) return
        val native = Resolution(width, height)
        sourceResolution = native
        val capped = native.limitedTo(videoDimensionLimit())
        active.scale(capped.width, capped.height)
    }

    private fun applyPendingSeek(active: MediaPlayer) {
        if (!pendingSeek || active.loading() || active.buffering()) return
        if (!active.canSeek()) {
            if (active.live() || active.ended()) pendingSeek = false
            return
        }
        val target = synchronizedPositionMillis(active)
        if (active.time() == target || active.seek(target) || active.ended()) pendingSeek = false
    }

    private fun updateAudio() {
        val output = audioOutput ?: return
        val categoryGain = Minecraft.getInstance().options.getFinalSoundSourceVolume(SoundSource.RECORDS)
        output.update(request, DifferangleClientPlayback.adjustGain(request, categoryGain))
    }

    private fun synchronizePlayback(active: MediaPlayer) {
        // Minecraft game ticks and WaterMedia's audio clock have slightly different rates. Comparing
        // their continuously advancing values and hard-seeking at a small threshold eventually causes
        // periodic seeks. With split Bilibili DASH streams those seeks can starve the video queue while
        // the audio/master clock keeps advancing. Playing sessions therefore free-run after their initial
        // authoritative seek; the server establishes a new anchor for explicit playback changes.
        if (effectivePlaying || !active.canSeek() || active.loading() || active.buffering()) return
        val actual = active.time()
        if (actual < 0L) return
        val target = synchronizedPositionMillis(active)
        if (abs(actual - target) > MAXIMUM_PAUSED_DRIFT_MILLIS) active.seek(target)
    }

    private fun monitorVideoFrames(active: MediaPlayer) {
        val now = System.nanoTime()
        if (!effectivePlaying || active.paused() || active.loading() || active.buffering() || active.error()) {
            observedPlayerTime = active.time()
            observedPlayerTimeNanos = now
            return
        }
        if (now - playerStartedNanos < PLAYER_STARTUP_GRACE_NANOS) return

        val currentTime = active.time()
        if (currentTime < 0L) return
        if (observedPlayerTimeNanos == 0L) {
            observedPlayerTime = currentTime
            observedPlayerTimeNanos = now
            return
        }
        if (now - observedPlayerTimeNanos < STALL_OBSERVATION_INTERVAL_NANOS) return

        val clockAdvanced = currentTime - observedPlayerTime
        observedPlayerTime = currentTime
        observedPlayerTimeNanos = now
        val lastFrame = lastCapturedFrameNanos
        val frameAge = if (lastFrame == 0L) now - playerStartedNanos else now - lastFrame
        if (clockAdvanced >= MINIMUM_CLOCK_ADVANCE_MILLIS && frameAge >= VIDEO_STALL_TIMEOUT_NANOS) {
            recoverStalledPlayer(active, currentTime, frameAge)
        }
    }

    private fun recoverStalledPlayer(active: MediaPlayer, playerTime: Long, frameAgeNanos: Long) {
        val target = synchronizedPositionMillis(active)
        recoveryCount++
        LOGGER.warn(
            "WaterMedia video stopped producing frames for {} ms while its clock advanced at {} ms " +
                "(server target {} ms); rebuilding player for {} (recovery #{})",
            frameAgeNanos / NANOS_PER_MILLISECOND,
            playerTime,
            target,
            config.sourceUrl,
            recoveryCount,
        )

        // Keep the uploaded texture visible until the replacement produces a frame.
        attempted = false
        synchronizationTicks = 0
        playerStartedNanos = 0L
        pendingSeek = false
        lastCapturedFrameNanos = 0L
        observedPlayerTime = -1L
        observedPlayerTimeNanos = 0L
        releasePlayer()
        try {
            // Bilibili playback uses expiring resolved DASH URLs. Reloading the MRL obtains fresh
            // stream URLs as well as resetting FFmpeg's demux/decode state.
            mrl = mrl?.reload()
        } catch (cause: Throwable) {
            fail(cause)
        }
    }

    /** 延后的时间轴此刻该在的位置，再过一遍外部登记的进度调整。 */
    private fun synchronizedPositionMillis(active: MediaPlayer?): Long =
        DifferangleClientPlayback.adjustMillis(request, timelineState(config, active?.duration() ?: 0L).targetMillis)

    private fun currentGameTime(fallback: MediaConfig): Long =
        Minecraft.getInstance().level?.gameTime ?: fallback.positionGameTime

    private fun record(gameTime: Long, next: MediaConfig, seeks: Boolean) {
        timeline.addLast(TimelineMoment(gameTime, next, seeks))
        dropPassedMoments(gameTime)
    }

    /** 时间轴已经走过的那一段只留最后一条，它是回答「之前在哪」时唯一用得上的。 */
    private fun dropPassedMoments(gameTime: Long) {
        val passed = gameTime - timelineDelay / MILLIS_PER_TICK
        while (timeline.size > 1 && timeline.elementAt(1).gameTime <= passed) timeline.removeFirst()
    }

    /**
     * 延后的时间轴此刻的状态：延后量之前那一刻的配置，和按它算出的目标位置。
     *
     * 最新的一条变化到得还不到一个延后量时，时间轴没走到它，它之前的状态这里不知道。位置从 0 起步的一条当作
     * 还没开始，停在开头等时间轴走到；从别处起步的照常从那里播。
     */
    private fun timelineState(fallback: MediaConfig, duration: Long): TimelineState {
        val gameTime = currentGameTime(fallback)
        dropPassedMoments(gameTime)
        val delayedGameTime = gameTime - timelineDelay / MILLIS_PER_TICK
        val moment = timeline.lastOrNull { it.gameTime <= delayedGameTime } ?: timeline.first()
        val state = moment.config
        val notReached = moment.gameTime > delayedGameTime && state.positionGameTime >= moment.gameTime - 1
        val playing = state.playing && (!notReached || state.positionSeconds > 0.0)
        var target = (state.positionAt(delayedGameTime) * 1000.0).roundToLong().coerceAtLeast(0L)
        if (duration > 0L) target = if (state.loop) Math.floorMod(target, duration) else target.coerceAtMost(duration)
        return TimelineState(state, playing, moment, target)
    }

    /**
     * 把播放状态对到延后的时间轴上：该不该播、目标位置在哪。每次请求变化后和每个客户端刻各做一次。
     *
     * 服务端的每一次变化都等延后量过去才在这里生效，所以开始、暂停和结束都晚一个延后量，这之前画面照常往前走。
     */
    private fun applyTimeline(active: MediaPlayer?, fallback: MediaConfig) {
        val state = timelineState(fallback, active?.duration() ?: 0L)
        val target = DifferangleClientPlayback.adjustMillis(request, state.targetMillis)
        val actual = active?.time() ?: -1L
        val moment = state.moment
        if (state.playing != effectivePlaying) {
            if (state.playing) {
                pendingSeek = actual < 0L || abs(actual - target) > CONTROL_SEEK_DRIFT_MILLIS
                active?.pause(false)
            } else {
                active?.pause(true)
                pendingSeek = actual < 0L || abs(actual - target) > MAXIMUM_PAUSED_DRIFT_MILLIS
            }
        } else if (moment !== effectiveMoment && state.playing && moment.seeks) {
            // 一直在播，但换到了另一段时间轴（中途定位过）：跟到新的位置
            pendingSeek = true
        }
        if (moment !== effectiveMoment && state.config.loop != effectiveConfig.loop) active?.repeat(state.config.loop)
        effectiveMoment = moment
        effectivePlaying = state.playing
        effectiveConfig = state.config
        endedByTimeline = state.config.finished
    }

    private fun pollExternalSeek() {
        val count = DifferangleClientPlayback.signalCount()
        if (seekTokens.size != count) seekTokens = IntArray(count)
        if (DifferangleClientPlayback.pollSeek(request, seekTokens)) pendingSeek = true
    }

    @Synchronized
    override fun textureView(): GpuTextureView? {
        RenderSystem.assertOnRenderThread()
        if (playbackEnded) return null
        synchronized(frameLock) {
            if (!hasPendingFrame) return texture?.textureView
            val current = texture
            if (current == null || current.pixels.width != pendingWidth || current.pixels.height != pendingHeight) {
                current?.close()
                val image = NativeImage(pendingWidth, pendingHeight, false)
                try {
                    copyPixelsToNativeImage(image)
                    texture = DynamicTexture({ "Differangle WaterMedia ${config.sourceUrl}" }, image)
                } catch (cause: Throwable) {
                    image.close()
                    throw cause
                }
            } else {
                copyPixelsToNativeImage(current.pixels)
                current.upload()
            }
            hasPendingFrame = false
        }
        return texture?.textureView
    }

    private fun copyPixelsToNativeImage(image: NativeImage) {
        val destination = image.pixelBytes
        destination.clear()
        for (argb in pendingPixels) {
            destination.put(((argb ushr 16) and 0xff).toByte())
            destination.put(((argb ushr 8) and 0xff).toByte())
            destination.put((argb and 0xff).toByte())
            destination.put(((argb ushr 24) and 0xff).toByte())
        }
        destination.flip()
    }

    private fun fail(cause: Throwable?) {
        if (failure != null || closed) return
        failure = cause?.message ?: "Unknown WaterMedia error"
        LOGGER.warn("Could not play media {}: {}", config.sourceUrl, failure, cause)
    }

    private fun releasePlayer() {
        val active = player
        playerGeneration++
        player = null
        audioOutput = null
        try {
            active?.release()
        } finally {
            synchronized(frameLock) { hasPendingFrame = false }
        }
    }

    private fun closeTexture() {
        val current = texture
        texture = null
        current?.close()
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        try {
            releasePlayer()
        } finally {
            synchronized(frameLock) {
                pendingPixels = IntArray(0)
                pendingWidth = 0
                pendingHeight = 0
            }
            closeTexture()
        }
    }

    companion object {
        private val LOGGER = LoggerFactory.getLogger("Differangle")
        private const val MAX_VIDEO_DIMENSION = 8192
        private const val SYNCHRONIZATION_INTERVAL_TICKS = 20
        private const val CONTROL_SEEK_DRIFT_MILLIS = 1_000L
        private const val MAXIMUM_PAUSED_DRIFT_MILLIS = 100L
        private const val NANOS_PER_MILLISECOND = 1_000_000L
        private const val MINIMUM_CLOCK_ADVANCE_MILLIS = 500L
        private const val STALL_OBSERVATION_INTERVAL_NANOS = 1_000_000_000L
        private const val VIDEO_STALL_TIMEOUT_NANOS = 5_000_000_000L
        private const val PLAYER_STARTUP_GRACE_NANOS = 15_000_000_000L
        private const val MILLIS_PER_TICK = 50L
    }

    init {
        record(currentGameTime(initialRequest.config), initialRequest.config, seeks = false)
        applyTimeline(null, initialRequest.config)
    }
}

/** 服务端时间轴的一次变化。[seeks] 表示它相对上一条换了位置或循环方式，时间轴走到它时画面要跟着定位。 */
private class TimelineMoment(val gameTime: Long, val config: MediaConfig, val seeks: Boolean)

/**
 * 延后的时间轴此刻的状态。
 *
 * @property targetMillis 按它算出的目标位置，毫秒，已经按循环方式和时长夹过，还没经过外部登记的进度调整
 */
private class TimelineState(
    val config: MediaConfig,
    val playing: Boolean,
    val moment: TimelineMoment,
    val targetMillis: Long,
)
