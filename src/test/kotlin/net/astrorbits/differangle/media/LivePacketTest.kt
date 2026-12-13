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
    fun invalidTracksAreRejected() {
        val id = UUID.randomUUID()
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, sound = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, mic = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, true, video = byteArrayOf(1)).valid())
        assertFalse(LivePacket(BlockPos.ZERO, id, id, false, video = ByteArray(LivePacket.MAX_FRAME + 1)).valid())
    }
}
