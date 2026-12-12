package net.astrorbits.differangle.client.media

import net.astrorbits.differangle.media.MediaRequest
import org.slf4j.LoggerFactory
import org.watermedia.api.util.SampleType
import java.nio.ByteBuffer

/**
 * 把画面正在播放的音乐 PCM 交给外部监听者。
 *
 * 安装后每次引擎排队一块音频都会回调一次，回调发生在喂音源的线程上：监听者必须在回调内读完或复制，
 * 不得保留缓冲区，也不得在这里做耗时操作。同一时刻可能有多个画面在放声音，回调带上画面坐标用于区分。
 * 交出去的数据已由 [PcmNormalizer] 统一成 48 kHz 立体声 16 位，监听者不必再关心媒体文件的原始格式。
 * 每一块都带着它在视频里的位置（第一格采样对应的毫秒数），不是按服务端时间轴推算出来的目标进度。
 */
object MusicTap {

    private val LOGGER = LoggerFactory.getLogger("Differangle")

    /** 引擎没有给出位置时 [Listener.onMusic] 收到的值，等于 `PcmTap.UNKNOWN_POSITION`。 */
    const val UNKNOWN_POSITION = Long.MIN_VALUE

    /** 收到一块音乐 PCM 的监听者。 */
    fun interface Listener {
        /**
         * @param x 播放这块媒体的画面所在 x 坐标
         * @param y 播放这块媒体的画面所在 y 坐标
         * @param z 播放这块媒体的画面所在 z 坐标
         * @param pcm 48 kHz 立体声 16 位交错采样，只在本回调内有效
         * @param queuedMillis 回调时引擎里已排队、还没播出去的毫秒数，含本次回调这一块
         * @param positionMillis 这一块第一格采样在视频里的位置，毫秒；引擎没有给出位置时是 [UNKNOWN_POSITION]
         */
        fun onMusic(x: Double, y: Double, z: Double, pcm: ShortArray, queuedMillis: Long, positionMillis: Long)
    }

    /** 当前监听者；同一时刻只有一个，后设置的覆盖前一个。 */
    @Volatile
    var listener: Listener? = null

    /**
     * 归一化一块交给引擎的 PCM，并交给当前监听者。
     *
     * 没有监听者时不做转换，输入不足一帧时跳过。这段代码运行在喂音源的线程上，不能把异常抛回引擎：
     * 归一化和监听者抛出的异常都记一条警告后放下这一块。
     *
     * @param request 这块画面当前的播放请求，监听者靠它的坐标区分是哪块画面
     * @param normalizer 这条播放会话自己的归一化器。重采样要跨块接着算，会话换了一个就要换一个新的。
     * @param pcm 交错采样，格式由 [channels]、[sampleRate] 和 [type] 描述，只在本调用内读取
     * @param queuedMillis 引擎里已排队、还没播出去的毫秒数，不含本次这一块；交给监听者时会加上这一块的时长
     * @param positionMillis 这一块第一格采样在视频里的位置，毫秒，原样转交给监听者
     */
    internal fun dispatch(
        request: MediaRequest,
        normalizer: PcmNormalizer,
        pcm: ByteBuffer,
        channels: Int,
        sampleRate: Int,
        type: SampleType,
        queuedMillis: Long,
        positionMillis: Long,
    ) {
        val target = listener ?: return
        val normalized = try {
            normalizer.normalize(pcm, channels, sampleRate, type)
        } catch (throwable: Throwable) {
            LOGGER.warn("Failed to normalize music PCM", throwable)
            return
        }
        if (normalized.isEmpty()) return
        val blockMillis = normalized.size / 2L * 1000L / 48_000L
        try {
            target.onMusic(request.x, request.y, request.z, normalized, queuedMillis + blockMillis, positionMillis)
        } catch (throwable: Throwable) {
            LOGGER.warn("Music tap listener failed", throwable)
        }
    }
}
