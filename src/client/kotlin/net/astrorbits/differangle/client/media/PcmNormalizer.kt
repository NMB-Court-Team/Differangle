package net.astrorbits.differangle.client.media

import org.watermedia.api.util.SampleType
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.floor
import kotlin.math.roundToInt

/**
 * 把一条播放会话交给引擎的交错 PCM 归一化成 48 kHz 立体声 16 位。
 *
 * 引擎的采样类型和采样率由媒体文件决定（可能是 S16、FLT，也可能是 44.1 kHz 或 5.1 声道），
 * 而 [MusicTap] 的监听方只按一种格式处理，所以在这里一次性转换：
 * 先按声道下混成立体声，再线性重采样到 48 kHz，最后量化成 16 位。
 *
 * 每条播放会话各用一个实例，在喂音源的线程上顺序调用。重采样要用到上一块的最后一帧和不足一格的余量，
 * 这两样留在实例里带给下一块。几条会话共用一个实例时，它们会互相覆盖这份状态，块边界会出现跳变。
 */
internal class PcmNormalizer {

    /** 上一块的采样率，赫兹；0 表示还没收到过采样。采样率变了，余量就从头算。 */
    private var sourceRate = 0

    /** 上一块最后一帧的左右声道，用来和本块第一帧插值。 */
    private var lastLeft = 0f
    private var lastRight = 0f

    /** 下一格输出相对下一块第一帧的位置，单位是源数据的帧；落在 -1 到 0 之间时，这一格插在上一块最后一帧与本块第一帧之间。 */
    private var phase = 0.0

    /**
     * 转换一块交错 PCM。
     *
     * @param pcm 交错采样，按 [type] 排列，只在本调用内读取
     * @param channels 声道数，至少 1
     * @param sampleRate 采样率，赫兹
     * @param type 单个采样的分量类型
     * @return 48 kHz 立体声 16 位交错采样；采样率不是正数或输入不足一帧时返回空数组
     */
    fun normalize(pcm: ByteBuffer, channels: Int, sampleRate: Int, type: SampleType): ShortArray {
        val channelCount = channels.coerceAtLeast(1)
        val frameBytes = type.bytes() * channelCount
        if (frameBytes <= 0 || sampleRate <= 0) return ShortArray(0)
        val source = pcm.duplicate().order(ByteOrder.nativeOrder())
        val frames = source.remaining() / frameBytes
        if (frames <= 0) return ShortArray(0)

        if (sampleRate != sourceRate) {
            sourceRate = sampleRate
            phase = 0.0
        }
        val stereo = downmix(source, frames, channelCount, type)
        val resampled = resample(stereo, frames, sampleRate)
        return toSigned16(resampled)
    }

    /** 把 [frames] 帧交错 PCM 按声道下混成立体声，每个采样归一化到 [-1, 1]。 */
    private fun downmix(source: ByteBuffer, frames: Int, channelCount: Int, type: SampleType): FloatArray {
        val stereo = FloatArray(frames * STEREO)
        for (frame in 0 until frames) {
            var left = 0f
            var right = 0f
            for (channel in 0 until channelCount) {
                val sample = readSample(source, type)
                when {
                    channelCount == 1 -> {
                        left += sample
                        right += sample
                    }
                    channel == 0 -> left += sample
                    channel == 1 -> right += sample
                    // 中置声道两耳各一半。
                    channel == 2 -> {
                        left += sample * 0.707f
                        right += sample * 0.707f
                    }
                    // 低频效果声道只补低频，下混时丢掉。
                    channel == 3 -> Unit
                    // 后环绕声道按 0.707 混到对应一侧。
                    channel == 4 -> left += sample * 0.707f
                    channel == 5 -> right += sample * 0.707f
                }
            }
            stereo[frame * STEREO] = left.coerceIn(-1f, 1f)
            stereo[frame * STEREO + 1] = right.coerceIn(-1f, 1f)
        }
        return stereo
    }

    /**
     * 把 [frames] 帧立体声线性重采样到 [SAMPLE_RATE]。采样率相同时原样返回。
     *
     * 第一格输出落在 [phase]，之后每格前进一个步长（[sampleRate] 除以 [SAMPLE_RATE]），只输出落在本块范围内的格。
     * 走出本块的那一格留给下一块：它的位置减去 [frames]，就是下一块开始时的 [phase]。
     */
    private fun resample(source: FloatArray, frames: Int, sampleRate: Int): FloatArray {
        if (sampleRate == SAMPLE_RATE) return source
        val step = sampleRate.toDouble() / SAMPLE_RATE
        val outputFrames = if (phase <= frames - 1.0) (floor((frames - 1.0 - phase) / step).toLong() + 1L).toInt() else 0
        val output = FloatArray(outputFrames * STEREO)
        var position = phase
        for (frame in 0 until outputFrames) {
            if (position < 0.0) {
                // 落在上一块最后一帧与本块第一帧之间。
                val fraction = (position + 1.0).toFloat()
                output[frame * STEREO] = lastLeft + (source[0] - lastLeft) * fraction
                output[frame * STEREO + 1] = lastRight + (source[1] - lastRight) * fraction
            } else {
                val index = position.toInt()
                val next = (index + 1).coerceAtMost(frames - 1)
                val fraction = (position - index).toFloat()
                for (channel in 0 until STEREO) {
                    val from = source[index * STEREO + channel]
                    val to = source[next * STEREO + channel]
                    output[frame * STEREO + channel] = from + (to - from) * fraction
                }
            }
            position += step
        }
        phase = position - frames
        lastLeft = source[(frames - 1) * STEREO]
        lastRight = source[(frames - 1) * STEREO + 1]
        return output
    }

    /** 从当前位置读一个归一化到 [-1, 1] 的单声道采样。 */
    private fun readSample(buffer: ByteBuffer, type: SampleType): Float = when (type) {
        SampleType.U8 -> ((buffer.get().toInt() and 0xFF) - 128) / 128f
        SampleType.S16 -> buffer.short.toFloat() / 32_768f
        SampleType.S32 -> buffer.int.toFloat() / 2_147_483_648f
        SampleType.FLT -> buffer.float
        SampleType.DBL -> buffer.double.toFloat()
    }

    /** 把 [-1, 1] 的浮点采样量化成 16 位整数。 */
    private fun toSigned16(source: FloatArray): ShortArray {
        val output = ShortArray(source.size)
        for (index in source.indices) {
            output[index] = (source[index] * 32_767f).roundToInt().coerceIn(-32_768, 32_767).toShort()
        }
        return output
    }

    private companion object {
        /** 归一化后的采样率，赫兹。 */
        const val SAMPLE_RATE = 48_000

        /** 归一化后的声道数。 */
        const val STEREO = 2
    }
}
