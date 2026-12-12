package net.astrorbits.differangle.world

import net.astrorbits.differangle.media.AudioAttenuation
import net.astrorbits.differangle.media.MediaSourceType
import net.minecraft.core.BlockPos
import net.minecraft.server.level.ServerLevel

/**
 * 把一块屏幕的播放状态拨到录像里的那一帧。
 *
 * 必须在服务端主线程调用。坐标上没有已加载的屏幕、来源或衰减无法识别、地址不合法，宽高、分辨率、帧率超出屏幕允许范围，
 * 或音量不在 0 到 [MediaConfig.MAX_VOLUME] 之间时返回 false，屏幕保持原样。
 * 宽高要在 0.125 到 64，分辨率每边 16 到 8192 且像素数不超过 33554432，帧率 1 到 240。音量照 [volume] 写，可听距离收拢到 1 到 256。
 * [layout] 为空时不改宽高、分辨率、帧率和镜子，来源、地址和播放字段仍会写回。来源是摄像机时忽略地址。
 * [durationMillis] 是调用方已知的媒体总时长，0 表示不知道、沿用屏幕当前值；来源类型或地址与屏幕当前值不同时，
 * 屏幕时长先按 [durationMillis] 重置（0 即清零），由客户端重新测量后上报。
 */
object ReplayScreens {
    data class ScreenLayout(
        val width: Float,
        val height: Float,
        val resX: Int,
        val resY: Int,
        val fps: Int,
        val mirror: Boolean,
    )

    fun apply(
        level: ServerLevel,
        pos: BlockPos,
        sourceType: String,
        url: String,
        playing: Boolean,
        loop: Boolean,
        positionSeconds: Double,
        volume: Float,
        audioEnabled: Boolean,
        attenuation: String,
        audibleDistance: Float,
    ): Boolean = apply(
        level, pos, sourceType, url, playing, loop, positionSeconds, volume, audioEnabled, attenuation, audibleDistance, null, 0L,
    )

    fun apply(
        level: ServerLevel,
        pos: BlockPos,
        sourceType: String,
        url: String,
        playing: Boolean,
        loop: Boolean,
        positionSeconds: Double,
        volume: Float,
        audioEnabled: Boolean,
        attenuation: String,
        audibleDistance: Float,
        layout: ScreenLayout?,
    ): Boolean = apply(
        level, pos, sourceType, url, playing, loop, positionSeconds, volume, audioEnabled, attenuation, audibleDistance, layout, 0L,
    )

    fun apply(
        level: ServerLevel,
        pos: BlockPos,
        sourceType: String,
        url: String,
        playing: Boolean,
        loop: Boolean,
        positionSeconds: Double,
        volume: Float,
        audioEnabled: Boolean,
        attenuation: String,
        audibleDistance: Float,
        layout: ScreenLayout?,
        durationMillis: Long,
    ): Boolean {
        val screen = runCatching { CameraController.screen(level, pos) }.getOrNull() ?: return false
        val type = runCatching { MediaSourceType.parse(sourceType) }.getOrNull() ?: return false
        val falloff = runCatching { AudioAttenuation.parse(attenuation) }.getOrNull() ?: return false
        val config = runCatching {
            val current = screen.config.media
            val sourceUrl = if (type.isMedia) url else ""
            val sourceChanged = current.sourceType != type || current.sourceUrl != sourceUrl
            val duration = when {
                sourceChanged -> durationMillis.coerceAtLeast(0L)
                durationMillis > 0L -> durationMillis
                else -> current.durationMillis
            }
            val media = current.copy(
                sourceType = type,
                sourceUrl = sourceUrl,
                playing = playing,
                loop = loop,
                audioEnabled = audioEnabled,
                volume = volume,
                attenuation = falloff,
                audibleDistance = audibleDistance.coerceIn(1f, 256f),
                durationMillis = duration,
            ).anchored(level.gameTime, positionSeconds.coerceAtLeast(0.0))
            val sized = if (layout == null) screen.config else screen.config.copy(
                width = layout.width,
                height = layout.height,
                resX = layout.resX,
                resY = layout.resY,
                fps = layout.fps,
                mirror = layout.mirror,
            )
            sized.copy(media = media)
        }.getOrNull() ?: return false
        screen.configure(config)
        return true
    }
}
