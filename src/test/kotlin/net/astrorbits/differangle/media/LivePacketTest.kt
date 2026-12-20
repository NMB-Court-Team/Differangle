package net.astrorbits.differangle.media

import io.netty.buffer.Unpooled
import net.minecraft.core.BlockPos
import net.minecraft.core.RegistryAccess
import net.minecraft.network.RegistryFriendlyByteBuf
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Test
import java.util.UUID

class LivePacketTest {
    @Test
    fun maximumPacketFitsServerboundPayload() {
        val packet = LivePacket(BlockPos(3, -60, 6), UUID.randomUUID(), UUID.randomUUID(), false,
            ByteArray(LivePacket.MAX_FRAME) { it.toByte() },
            ByteArray(LivePacket.STEREO) { 42 }, ByteArray(LivePacket.STEREO / 2) { 33 })
        val buffer = RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY)
        try {
            LivePacket.CODEC.encode(buffer, packet)
            assertTrue(buffer.readableBytes() <= 32767)
            val decoded = LivePacket.CODEC.decode(buffer)
            assertTrue(decoded.valid())
            assertEquals(packet.pos, decoded.pos)
            assertEquals(packet.screen, decoded.screen)
            assertEquals(packet.session, decoded.session)
            assertArrayEquals(packet.video, decoded.video)
            assertArrayEquals(packet.sound, decoded.sound)
            assertArrayEquals(packet.mic, decoded.mic)
            assertEquals(0, buffer.readableBytes())
            assertTrue(decoded.stop().valid())
        } finally {
            buffer.release()
        }
    }

    @Test
    fun fragmentsCarryAudioOnceAndRecoverAtNextFrame() {
        val id = UUID.randomUUID()
        val bytes = ByteArray(LivePacket.MAX_FRAME * 3 + 1) { it.toByte() }
        val packet = LivePacket(BlockPos.ZERO, id, id, false, bytes, ByteArray(LivePacket.STEREO))
        val parts = packet.split()
        assertEquals(4, parts.size)
        assertTrue(parts.all { it.valid() })
        assertEquals(1, parts.count { it.sound.isNotEmpty() })
        val assembler = LiveFrameAssembler()
        assertNull(assembler.accept(parts[0]))
        assertNull(assembler.accept(parts[2]))
        assertNull(assembler.accept(parts[3]))
        val delivered = parts.mapNotNull(assembler::accept).single()
        assertArrayEquals(bytes, delivered.video)
        assertArrayEquals(packet.sound, delivered.sound)
        assertTrue(delivered.validDelivery())
        assertFalse(delivered.valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, byteArrayOf(0), part = 0, count = 2).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, byteArrayOf(0), part = 1, count = 1).valid())
    }

    @Test
    fun completeFrameFitsClientboundCodecAndStaysOutOfServerboundCodec() {
        val id = UUID.randomUUID()
        val full = LivePacket(BlockPos.ZERO, id, id, false, ByteArray(LivePacket.MAX_VIDEO) { it.toByte() },
            ByteArray(LivePacket.STEREO), ByteArray(LivePacket.STEREO / 2))
        val assembler = LiveFrameAssembler()
        val complete = full.split().mapNotNull(assembler::accept).single()
        val buffer = RegistryFriendlyByteBuf(Unpooled.buffer(), RegistryAccess.EMPTY)
        try {
            LivePacket.DELIVERY.encode(buffer, complete)
            assertTrue(buffer.readableBytes() < 1048576)
            val decoded = LivePacket.DELIVERY.decode(buffer)
            assertTrue(decoded.validDelivery())
            assertFalse(decoded.valid())
            assertArrayEquals(full.video, decoded.video)
            assertArrayEquals(full.sound, decoded.sound)
            assertArrayEquals(full.mic, decoded.mic)
        } finally {
            buffer.release()
        }
    }

    @Test
    fun slowViewerKeepsAudioAndRecoversIndependently() {
        val id = UUID.randomUUID()
        val packet = LivePacket(BlockPos.ZERO, id, id, false, byteArrayOf(1), ByteArray(LivePacket.STEREO))
        val slow = LiveDelivery()
        repeat(4) { assertSame(packet, slow.reserve(packet)) }
        repeat(4) {
            val onlyAudio = slow.reserve(packet)!!
            assertTrue(onlyAudio.video.isEmpty())
            assertSame(packet.sound, onlyAudio.sound)
        }
        assertNull(slow.reserve(packet))
        assertSame(packet, LiveDelivery().reserve(packet))
        repeat(8) { slow.complete() }
        assertSame(packet, slow.reserve(packet))
    }

    @Test
    fun invalidTracksAreRejected() {
        val id = UUID.randomUUID()
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, sound = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, mic = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, true, video = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, video = ByteArray(LivePacket.MAX_FRAME + 1)).valid())
    }
}
