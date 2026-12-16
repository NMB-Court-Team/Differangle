package net.astrorbits.differangle.studio

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MicrophoneGain {
    private var gain = 1.0
    var levelDb: Int? = null
        private set

    // 每帧为 50 ms 单声道 S16LE。原地处理，发送后不再持有采样。
    fun process(data: ByteArray?, volume: Int): ByteArray {
        if (data == null || data.isEmpty() || volume == 0) {
            levelDb = null
            if (volume == 0) gain = 1.0
            return byteArrayOf()
        }
        val samples = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val size = samples.limit()
        var energy = 0L
        for (i in 0 until size) {
            val sample = samples[i].toInt()
            energy += sample * sample
        }
        val rms = sqrt(energy.toDouble() / size)
        // 低于约 -48 dBFS 时不增加增益，避免停顿时放大底噪。人声目标约为 -18 dBFS。
        val activity = ((rms - 128) / 256).coerceIn(0.0, 1.0)
        val target = 1.0 + activity * ((4096.0 / rms.coerceAtLeast(1.0)).coerceIn(1.0, 8.0) - 1.0)
        // 音量突增时快速降低增益，恢复时放慢，避免每个音节都引起明显的音量变化。
        val end = if (target < gain) target else gain + (target - gain) * 0.35
        val ramp = if (end < gain) 120 else size
        val step = (end - gain) / ramp
        val manual = volume / 100.0
        var outputEnergy = 0L
        for (i in 0 until size) {
            val scaled = samples[i] * (gain + step * minOf(i + 1, ramp)) * manual
            val sample = limit(scaled)
            samples.put(i, sample.toShort())
            outputEnergy += sample * sample
        }
        gain = end
        levelDb = if (outputEnergy == 0L) null else (10 * log10(outputEnergy.toDouble() / size / (32768.0 * 32768))).roundToInt()
        return data
    }

    private fun limit(value: Double): Int {
        val excess = abs(value) - 24576
        if (excess <= 0) return value.roundToInt()
        val magnitude = 24576 + 8191 * excess / (8191 + excess)
        return Math.copySign(magnitude, value).roundToInt()
    }

    companion object {
        const val MAX_PERCENT = 400
    }
}
