package net.astrorbits.differangle.media

import net.astrorbits.differangle.world.ScreenBlockEntity
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.PlayerLookup
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.core.BlockPos
import net.minecraft.network.RegistryFriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import java.util.UUID

enum class LiveQuality(val width: Int, val height: Int, val fps: Int) {
    LOW(384, 216, 20), STANDARD(640, 360, 20), HIGH(1280, 720, 10)
}

// 同一帧分片按顺序发送，只有首片可附带 50 ms 的 48 kHz S16LE 立体声原声和单声道麦克风。
class LivePacket(
    val pos: BlockPos, val screen: UUID, val session: UUID, val end: Boolean,
    val video: ByteArray = byteArrayOf(), val sound: ByteArray = byteArrayOf(), val mic: ByteArray = byteArrayOf(),
    val part: Int = 0, val count: Int = 1,
) : CustomPacketPayload {
    override fun type() = TYPE
    fun stop() = LivePacket(pos, screen, session, true)
    fun valid() = count in 1..MAX_PARTS && part in 0 until count &&
        (part == 0 || sound.isEmpty() && mic.isEmpty()) &&
        (count == 1 || video.isNotEmpty()) && (part == count - 1 || video.size == MAX_FRAME) &&
        video.size <= MAX_FRAME && (sound.isEmpty() || sound.size == STEREO) &&
        (mic.isEmpty() || mic.size == STEREO / 2) && (!end || video.isEmpty() && sound.isEmpty() && mic.isEmpty())

    companion object {
        const val MAX_PARTS = 8
        const val MAX_FRAME = 17500
        const val STEREO = 9600
        val TYPE = CustomPacketPayload.Type<LivePacket>(Identifier.fromNamespaceAndPath("differangle", "studio_frame_v2"))
        val CODEC = object : StreamCodec<RegistryFriendlyByteBuf, LivePacket> {
            override fun decode(buf: RegistryFriendlyByteBuf) = LivePacket(
                buf.readBlockPos(), buf.readUUID(), buf.readUUID(), buf.readBoolean(),
                buf.readByteArray(MAX_FRAME), buf.readByteArray(STEREO), buf.readByteArray(STEREO / 2),
                buf.readByte().toInt(), buf.readByte().toInt(),
            )
            override fun encode(buf: RegistryFriendlyByteBuf, value: LivePacket) {
                buf.writeBlockPos(value.pos)
                buf.writeUUID(value.screen)
                buf.writeUUID(value.session)
                buf.writeBoolean(value.end)
                buf.writeByteArray(value.video)
                buf.writeByteArray(value.sound)
                buf.writeByteArray(value.mic)
                buf.writeByte(value.part)
                buf.writeByte(value.count)
            }
        }
    }

    fun split(): List<LivePacket> {
        if (video.size <= MAX_FRAME) return listOf(this)
        val total = (video.size + MAX_FRAME - 1) / MAX_FRAME
        require(total <= MAX_PARTS) { "Live frame exceeds the packet limit" }
        return List(total) { index ->
            val piece = video.copyOfRange(index * MAX_FRAME, minOf(video.size, (index + 1) * MAX_FRAME))
            if (index == 0) LivePacket(pos, screen, session, false, piece, sound, mic, index, total)
            else LivePacket(pos, screen, session, false, piece, part = index, count = total)
        }
    }
}

class LiveFrameAssembler {
    private var expected = 0
    private var count = 0
    private val buffer = java.io.ByteArrayOutputStream()

    fun accept(packet: LivePacket): ByteArray? {
        if (!packet.valid()) return null
        if (packet.part == 0) {
            buffer.reset()
            expected = 0
            count = packet.count
            if (count == 1) return packet.video.takeIf { it.isNotEmpty() }
        }
        if (packet.part != expected || packet.count != count) {
            count = 0
            return null
        }
        buffer.write(packet.video)
        if (++expected < count) return null
        count = 0
        return buffer.toByteArray()
    }
}

object LiveRelay {
    private class Broadcast(val owner: ServerPlayer, val stop: LivePacket, var lastTick: Int) {
        var frames = 0
        var parts = 0
    }
    private val active = mutableMapOf<UUID, Broadcast>()

    fun initialize() {
        PayloadTypeRegistry.serverboundPlay().register(LivePacket.TYPE, LivePacket.CODEC)
        ServerLifecycleEvents.SERVER_STOPPED.register { active.clear() }
        PayloadTypeRegistry.clientboundPlay().register(LivePacket.TYPE, LivePacket.CODEC)
        ServerPlayNetworking.registerGlobalReceiver(LivePacket.TYPE) { packet, context ->
            val sender = context.player()
            val level = sender.level()
            val tick = context.server().tickCount
            val current = active[packet.screen]
            if (!packet.valid() || !sender.permissions().hasPermission(Permissions.COMMANDS_GAMEMASTER) ||
                !level.hasChunkAt(packet.pos)) return@registerGlobalReceiver
            val screen = level.getBlockEntity(packet.pos) as? ScreenBlockEntity ?: return@registerGlobalReceiver
            if (screen.screenUuid != packet.screen || !screen.config.enabled) return@registerGlobalReceiver
            if (current != null && (current.owner !== sender || current.stop.session != packet.session)) {
                if (!packet.end) ServerPlayNetworking.send(sender, packet.stop())
                return@registerGlobalReceiver
            }
            if (packet.end) {
                active.remove(packet.screen) ?: return@registerGlobalReceiver
            } else {
                if (current == null && active.values.any { it.owner === sender }) return@registerGlobalReceiver
                val stream = current ?: Broadcast(sender, packet.stop(), tick).also { active[packet.screen] = it }
                if (stream.lastTick != tick) {
                    stream.frames = 0
                    stream.parts = 0
                }
                if (packet.part == 0) stream.frames++
                if (stream.frames > 2 || ++stream.parts > 2 * LivePacket.MAX_PARTS) return@registerGlobalReceiver
                stream.lastTick = tick
            }
            PlayerLookup.tracking(level, packet.pos).forEach {
                if (ServerPlayNetworking.canSend(it, LivePacket.TYPE)) ServerPlayNetworking.send(it, packet)
            }
        }
        ServerTickEvents.END_SERVER_TICK.register { server ->
            active.values.removeIf { it.owner.isRemoved || server.tickCount - it.lastTick > 60 }
        }
    }
}
