package net.astrorbits.differangle.client.media

import net.astrorbits.differangle.client.world.WorldClient
import net.astrorbits.differangle.media.AudioEmitter
import net.astrorbits.differangle.media.MediaRequest
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 客户端播放进度与音量的外部调整。
 *
 * 延后量、定位信号和各类调整都只在客户端线程上被调用。
 * 没有登记时，进度保持 Differangle 自己算出的毫秒，也不会额外定位；音量保持屏幕配置的音量乘本机「唱片机」音量。
 * 每个播放会话各自记住每个定位信号上次的 token。token 没变时不再问要不要定位。
 */
object DifferangleClientPlayback {
    private val adjusters = CopyOnWriteArrayList<PositionAdjuster>()
    private val gainAdjusters = CopyOnWriteArrayList<GainAdjuster>()
    private val delays = CopyOnWriteArrayList<DelayProvider>()
    private val signals = CopyOnWriteArrayList<SeekSignal>()

    /**
     * 登记一个进度调整。后登记的调整看到的是前一个调整的结果。
     *
     * @param adjuster 把 Differangle 算出的毫秒改成实际使用的毫秒。
     */
    fun registerPositionAdjuster(adjuster: PositionAdjuster) {
        adjusters.add(adjuster)
    }

    /**
     * 登记一个画面音量调整。后登记的调整看到的是前一个调整的结果。
     *
     * 调整的是画面音量里「唱片机」音量那一份，画面配置的音量之后照常乘上去。它只作用于画面自带的声音，
     * 不作用于经 [SpeakerStream] 这类入口直接交给引擎的声音。每个客户端刻都会问一次，期间返回不同的值，音量就跟着变；
     * 返回 0 就是把这块画面自带的声音关掉。
     *
     * @param adjuster 把本机「唱片机」音量改成实际参与相乘的值。
     */
    fun registerGainAdjuster(adjuster: GainAdjuster) {
        gainAdjusters.add(adjuster)
    }

    /**
     * 登记一个时间轴延后量。每个提供者只看到播放请求，看不到别的提供者的回答；回答逐个相加，总和是这块画面总共延后多少。
     *
     * 延后的画面按「晚这么多的服务端时间轴」走：开始、暂停和结束都晚这么多才生效，定位的目标也相应往后挪。
     * 刚开始的那段时间目标位置还不到 0，画面停在开头，到了才开始播。延后量在演出中途变了的话，
     * 用定位信号让画面跳到新的位置。
     *
     * @param provider 回答这块画面的播放比服务端时间轴晚多少毫秒，不小于 0。
     */
    fun registerDelayProvider(provider: DelayProvider) {
        delays.add(provider)
    }

    /**
     * 登记一个定位信号。同一实例可以登记多次，每次各自记 token。
     *
     * @param signal 用 token 表示“该不该再定位一次”，token 变化时才看 [SeekSignal.seek]。
     */
    fun registerSeekSignal(signal: SeekSignal) {
        signals.add(signal)
    }

    /** 这块画面此刻绑定的音箱，与交给媒体会话的那份一致；这块位置上没有已加载的画面时返回空列表。 */
    fun speakersAt(x: Int, y: Int, z: Int): List<AudioEmitter> = WorldClient.boundSpeakers(x, y, z)

    internal fun signalCount(): Int = signals.size

    internal fun adjustMillis(request: MediaRequest, proposedMillis: Long): Long {
        var millis = proposedMillis
        for (adjuster in adjusters) millis = adjuster.adjustMillis(request, millis)
        return millis
    }

    internal fun adjustGain(request: MediaRequest, proposedGain: Float, live: Boolean = false): Float {
        var gain = proposedGain
        for (adjuster in gainAdjusters) {
            gain = if (live) adjuster.adjustLiveGain(request, gain) else adjuster.adjustGain(request, gain)
        }
        return gain
    }

    internal fun delayMillis(request: MediaRequest): Long {
        var delay = 0L
        for (provider in delays) delay += provider.delayMillis(request).coerceAtLeast(0L)
        return delay
    }

    internal fun pollSeek(request: MediaRequest, seen: IntArray): Boolean {
        var seek = false
        for (index in signals.indices) {
            if (index >= seen.size) break
            val signal = signals[index]
            val token = signal.token(request)
            if (seen[index] == token) continue
            seen[index] = token
            if (signal.seek(request)) seek = true
        }
        return seek
    }

    fun interface PositionAdjuster {
        /**
         * @param request 这块画面当前的播放请求。
         * @param proposedMillis 前一个调整的结果。第一个调整收到 Differangle 算出的目标进度，毫秒，不小于 0。后面的调整不保证不小于 0。
         * @return 这次实际使用的进度，毫秒。画面和这条媒体自带的声音共用这个数。
         */
        fun adjustMillis(request: MediaRequest, proposedMillis: Long): Long
    }

    fun interface GainAdjuster {
        /**
         * @param request 这块画面当前的播放请求。
         * @param proposedGain 前一个调整的结果。第一个调整收到本机「唱片机」音量，不小于 0。后面的调整不保证不小于 0。
         * @return 「唱片机」音量这一项实际使用的值；最终音量是它再乘画面配置的音量。
         */
        fun adjustGain(request: MediaRequest, proposedGain: Float): Float

        /** Studio 原声和麦克风不经过媒体音乐监听器，可单独调整。 */
        fun adjustLiveGain(request: MediaRequest, proposedGain: Float): Float = adjustGain(request, proposedGain)
    }

    /** 回答一块画面的时间轴延后量。 */
    fun interface DelayProvider {
        /**
         * @param request 这块画面当前的播放请求。
         * @return 这块画面的播放比服务端时间轴晚多少毫秒，不小于 0。
         */
        fun delayMillis(request: MediaRequest): Long
    }

    interface SeekSignal {
        /**
         * 会话上次看到的值变了，才会再调用 [seek]。
         *
         * @param request 这块画面当前的播放请求。
         * @return 当前定位代次。同一代次里重复调用应返回同一个值。
         */
        fun token(request: MediaRequest): Int

        /**
         * @param request 这块画面当前的播放请求。
         * @return token 刚变化时是否定位到调整后的进度。
         */
        fun seek(request: MediaRequest): Boolean
    }
}
