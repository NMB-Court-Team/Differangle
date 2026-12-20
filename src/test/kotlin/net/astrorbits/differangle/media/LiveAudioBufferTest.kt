package net.astrorbits.differangle.media

import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class LiveAudioBufferTest {
    private val audio = LiveAudioBuffer()
    private val frames = mutableListOf<ShortArray>()
    private val empty = byteArrayOf()
    private val sound = pcm(2400, 500, -400)

    private fun pcm(count: Int, vararg values: Int): ByteArray {
        val bytes = ByteBuffer.allocate(count * values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(count) { for (v in values) bytes.putShort(v.toShort()) }
        return bytes.array()
    }

    private fun send(data: ByteBuffer): Boolean {
        frames.add(ShortArray(LivePacket.STEREO / 2).also { data.asShortBuffer().get(it) })
        return true
    }

    @Test
    fun missingMicFadesOnlyVoiceAndPreservesOriginalStereo() {
        val mic = pcm(2400, -9169)
        for (chunk in listOf(mic, mic, empty, mic, mic)) audio.add(sound, chunk, 0)
        audio.drain(0, false, true, ::send)
        assertEquals(5, frames.size)
        assertEquals(-8669, frames[1].first().toInt())
        assertEquals(500, frames[1][4798].toInt())
        assertEquals(-400, frames[1].last().toInt())
        assertArrayEquals(ShortArray(4800) { if (it % 2 == 0) 500 else -400 }, frames[2])
        assertEquals(500, frames[3][0].toInt())
        assertEquals(-400, frames[3][1].toInt())
        assertEquals(-8669, frames[3][288].toInt())
        assertEquals(-9569, frames[3].last().toInt())
        assertEquals(0, frames.last().last().toInt())
        assertTrue(audio.empty)
    }

    @Test
    fun burstThenEmptyTickDoesNotDropOrDuplicateFramesWhenSinkIsFull() {
        val tick = 50_000_000L
        for (id in 1..2) audio.add(empty, pcm(2400, id * 100), 0)
        audio.drain(0, false, false, ::send)
        audio.drain(tick, false, false, ::send)
        assertTrue(frames.isEmpty())
        audio.add(empty, pcm(2400, 300), tick * 2)
        audio.drain(tick * 2, false, false) { frames.isEmpty() && send(it) }
        assertEquals(1, frames.size)
        audio.drain(tick * 3, true, false, ::send)
        assertEquals(2, frames.size)
        audio.drain(tick * 3, true, true, ::send)
        assertEquals(listOf(100, 200, 300), frames.map { it[2000].toInt() })
        assertTrue(audio.empty)
    }

    @Test
    fun shortBurstsPlayWithoutWaitingForeverAndClearResetsHistory() {
        audio.add(sound, empty, 0)
        audio.drain(100_000_000L, false, false, ::send)
        assertEquals(1, frames.size)
        assertEquals(0, frames.first().first().toInt())
        assertEquals(0, frames.first().last().toInt())
        audio.add(sound, empty, 0)
        audio.clear()
        audio.drain(200_000_000L, false, true, ::send)
        assertEquals(1, frames.size)
    }
}
