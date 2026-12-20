package net.astrorbits.differangle.media

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** 每包 50 ms。只保留音频数组，避免等待声卡时占用视频帧。 */
class LiveAudioBuffer {
    private class Frame(val sound: ByteArray, val mic: ByteArray, val received: Long)

    private val queue = ArrayDeque<Frame>()
    private val pcm = ByteBuffer.allocateDirect(LivePacket.STEREO).order(ByteOrder.LITTLE_ENDIAN)
    private var soundContinues = false
    private var micContinues = false
    val empty get() = queue.isEmpty()

    fun add(sound: ByteArray, mic: ByteArray, now: Long) {
        if (sound.isEmpty() && mic.isEmpty()) return
        if (queue.size >= 6) {
            queue.removeFirst()
            soundContinues = false
            micContinues = false
        }
        queue.addLast(Frame(sound, mic, now))
    }

    fun clear() {
        queue.clear()
        soundContinues = false
        micContinues = false
    }

    /** 开播或断流后先缓冲。保留一包以判断下一包是否缺轨，停播时排空尾音。 */
    fun drain(now: Long, playing: Boolean, ending: Boolean, send: (ByteBuffer) -> Boolean) {
        if (queue.isEmpty()) return
        if (!playing) {
            soundContinues = false
            micContinues = false
            if (!ending && queue.size < 3 && now - queue.first().received < 100_000_000L) return
        }
        while (queue.isNotEmpty()) {
            val frame = queue.first()
            val next = queue.getOrNull(1)
            if (!ending && next == null && now - frame.received < 75_000_000L) return
            val soundNext = frame.sound.isNotEmpty() && next != null && next.sound.isNotEmpty()
            val micNext = frame.mic.isNotEmpty() && next != null && next.mic.isNotEmpty()
            val sound = ByteBuffer.wrap(frame.sound).order(ByteOrder.LITTLE_ENDIAN)
            val mic = ByteBuffer.wrap(frame.mic).order(ByteOrder.LITTLE_ENDIAN)
            pcm.clear()
            repeat(SAMPLES) { i ->
                val voice = if (mic.hasRemaining()) fade(mic.short, i, micContinues, micNext) else 0
                repeat(2) {
                    val sample = if (sound.hasRemaining()) fade(sound.short, i, soundContinues, soundNext) else 0
                    pcm.putShort((sample + voice).coerceIn(-32768, 32767).toShort())
                }
            }
            if (!send(pcm.flip())) return
            soundContinues = soundNext
            micContinues = micNext
            queue.removeFirst()
        }
    }

    private fun fade(sample: Short, i: Int, previous: Boolean, next: Boolean): Int = when {
        !previous && i < RAMP -> sample * i / RAMP
        !next && i >= SAMPLES - RAMP -> sample * (SAMPLES - 1 - i) / RAMP
        else -> sample.toInt()
    }

    private companion object {
        const val SAMPLES = LivePacket.STEREO / 4
        const val RAMP = 144 // 48 kHz 下的 3 ms
    }
}
