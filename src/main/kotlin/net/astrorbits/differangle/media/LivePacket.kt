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

// 每包最多包含一帧 JPEG 和 50 ms 的 48 kHz S16LE 原声（立体声）与麦克风（单声道）。
class LivePacket(
    val pos: BlockPos, val screen: UUID, val session: UUID, val end: Boolean,
    val video: ByteArray = byteArrayOf(), val sound: ByteArray = byteArrayOf(), val mic: ByteArray = byteArrayOf(),
) : CustomPacketPayload {
    override fun type() = TYPE
    fun stop() = LivePacket(pos, screen, session, true)
    fun valid() = video.size <= MAX_FRAME && (sound.isEmpty() || sound.size == STEREO) &&
        (mic.isEmpty() || mic.size == STEREO / 2) && (!end || video.isEmpty() && sound.isEmpty() && mic.isEmpty())

    companion object {
        const val WIDTH = 384
        const val HEIGHT = 216
        const val MAX_FRAME = 17500
        const val STEREO = 9600
        val TYPE = CustomPacketPayload.Type<LivePacket>(Identifier.fromNamespaceAndPath("differangle", "studio_frame"))
        val CODEC = object : StreamCodec<RegistryFriendlyByteBuf, LivePacket> {
            override fun decode(buf: RegistryFriendlyByteBuf) = LivePacket(
                buf.readBlockPos(), buf.readUUID(), buf.readUUID(), buf.readBoolean(),
                buf.readByteArray(MAX_FRAME), buf.readByteArray(STEREO), buf.readByteArray(STEREO / 2),
            )
            override fun encode(buf: RegistryFriendlyByteBuf, value: LivePacket) {
                buf.writeBlockPos(value.pos)
                buf.writeUUID(value.screen)
                buf.writeUUID(value.session)
                buf.writeBoolean(value.end)
                buf.writeByteArray(value.video)
                buf.writeByteArray(value.sound)
                buf.writeByteArray(value.mic)
            }
        }
    }
}

object LiveRelay {
    private class Broadcast(val owner: ServerPlayer, val stop: LivePacket, var lastTick: Int) {
        var burst = 0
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
                if (stream.lastTick != tick) stream.burst = 0
                if (++stream.burst > 2) return@registerGlobalReceiver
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
