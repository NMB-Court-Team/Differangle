package net.astrorbits.differangle.media

import net.astrorbits.differangle.world.ScreenBlockEntity
import net.astrorbits.differangle.DifferangleEvents
import net.minecraft.server.level.ServerLevel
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
import net.minecraft.network.protocol.common.ClientboundCustomPayloadPacket
import java.util.UUID
import java.util.WeakHashMap
import java.util.concurrent.atomic.AtomicInteger
import org.slf4j.LoggerFactory

enum class LiveQuality(val width: Int, val height: Int, val fps: Int) {
    LOW(384, 216, 20), STANDARD(640, 360, 20), HIGH(1280, 720, 30), FULL_HD(1920, 1080, 30)
}

// 同一帧分片按顺序发送，只有首片可附带 50 ms 的 48 kHz S16LE 立体声原声和单声道麦克风。
class LivePacket(
    val pos: BlockPos, val screen: UUID, val session: UUID, val end: Boolean,
    val video: ByteArray = byteArrayOf(), val sound: ByteArray = byteArrayOf(), val mic: ByteArray = byteArrayOf(),
    val part: Int = 0, val count: Int = 1,
) : CustomPacketPayload {
    override fun type() = TYPE
    fun stop() = LivePacket(pos, screen, session, true)
    fun validDelivery() = part == 0 && count == 1 && video.size <= MAX_VIDEO && validTracks()
    private fun validTracks() = (sound.isEmpty() || sound.size == STEREO) &&
        (mic.isEmpty() || mic.size == STEREO / 2) && (!end || video.isEmpty() && sound.isEmpty() && mic.isEmpty())

    fun valid() = count in 1..MAX_PARTS && part in 0 until count &&
        (part == 0 || sound.isEmpty() && mic.isEmpty()) &&
        (count == 1 || video.isNotEmpty()) && (part == count - 1 || video.size == MAX_FRAME) &&
        video.size <= MAX_FRAME && validTracks()

    companion object {
        const val MAX_PARTS = 12
        const val MAX_FRAME = 17500
        const val MAX_VIDEO = MAX_FRAME * MAX_PARTS
        const val STEREO = 9600
        val TYPE = CustomPacketPayload.Type<LivePacket>(Identifier.fromNamespaceAndPath("differangle", "studio_frame_v3"))
        val CODEC = codec(MAX_FRAME)
        val DELIVERY = codec(MAX_VIDEO)
        private fun codec(limit: Int) = object : StreamCodec<RegistryFriendlyByteBuf, LivePacket> {
            override fun decode(buf: RegistryFriendlyByteBuf) = LivePacket(
                buf.readBlockPos(), buf.readUUID(), buf.readUUID(), buf.readBoolean(),
                buf.readByteArray(limit), buf.readByteArray(STEREO), buf.readByteArray(STEREO / 2),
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
    private var first: LivePacket? = null
    private val buffer = java.io.ByteArrayOutputStream()

    fun accept(packet: LivePacket): LivePacket? {
        if (!packet.valid()) return null
        if (packet.part == 0) {
            buffer.reset()
            first = null
            if (packet.count == 1) return packet
            first = packet
            expected = 0
        }
        val head = first ?: return null
        if (packet.part != expected || packet.count != head.count || packet.session != head.session ||
            packet.pos != head.pos || packet.screen != head.screen) {
            first = null
            return null
        }
        buffer.write(packet.video)
        if (++expected < head.count) return null
        first = null
        return LivePacket(head.pos, head.screen, head.session, false, buffer.toByteArray(), head.sound, head.mic)
    }
}

// 服务端线程决定是否发送，Netty 写完后释放名额。慢连接只跳过自己的画面。
internal class LiveDelivery {
    private val pending = AtomicInteger()

    fun reserve(packet: LivePacket): LivePacket? {
        val size = pending.get()
        if (size >= 8) return null
        val outgoing = if (size >= 4 && packet.video.isNotEmpty()) {
            if (packet.sound.isEmpty() && packet.mic.isEmpty()) return null
            LivePacket(packet.pos, packet.screen, packet.session, false, sound = packet.sound, mic = packet.mic)
        } else packet
        pending.incrementAndGet()
        return outgoing
    }

    fun complete() { pending.decrementAndGet() }
}

object LiveRelay {
    private class Broadcast(val owner: ServerPlayer, val stop: LivePacket, var lastTick: Int) {
        val level = owner.level()
        val assembler = LiveFrameAssembler()
        var frames = 0
        var parts = 0
    }
    private val active = mutableMapOf<UUID, Broadcast>()

    private val deliveries = WeakHashMap<ServerPlayer, LiveDelivery>()

    fun initialize() {
        PayloadTypeRegistry.serverboundPlay().register(LivePacket.TYPE, LivePacket.CODEC)
        ServerLifecycleEvents.SERVER_STARTED.register {
            LoggerFactory.getLogger("Differangle").info("[studio] started live relay on the game connection")
        }
        ServerLifecycleEvents.SERVER_STOPPED.register { active.clear(); deliveries.clear() }
        PayloadTypeRegistry.clientboundPlay().register(LivePacket.TYPE, LivePacket.DELIVERY)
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
            val complete = if (packet.end) {
                active.remove(packet.screen) ?: return@registerGlobalReceiver
                packet
            } else {
                if (current == null && (packet.part != 0 || active.values.any { it.owner === sender })) return@registerGlobalReceiver
                val stream = current ?: Broadcast(sender, packet.stop(), tick).also { active[packet.screen] = it }
                if (stream.lastTick != tick) {
                    stream.frames = 0
                    stream.parts = 0
                }
                if (packet.part == 0) stream.frames++
                if (stream.frames > 4 || ++stream.parts > 4 * LivePacket.MAX_PARTS) return@registerGlobalReceiver
                stream.lastTick = tick
                stream.assembler.accept(packet) ?: return@registerGlobalReceiver
            }
            DifferangleEvents.LIVE_FRAME.invoker().onFrame(level, complete)
            deliver(level, complete)
        }
        ServerTickEvents.END_SERVER_TICK.register { server ->
            active.values.removeIf {
                if (!it.owner.isRemoved && server.tickCount - it.lastTick <= 60) return@removeIf false
                DifferangleEvents.LIVE_FRAME.invoker().onFrame(it.level, it.stop)
                deliver(it.level, it.stop)
                true
            }
        }
    }

    /** 在服务端主线程重播，按坐标找到当前基座。已开播的屏幕优先，重播不触发录制事件。 */
    fun replay(level: ServerLevel, pos: BlockPos, session: UUID, end: Boolean,
               video: ByteArray, sound: ByteArray, mic: ByteArray): Boolean {
        if (!level.hasChunkAt(pos)) return false
        val screen = level.getBlockEntity(pos) as? ScreenBlockEntity ?: return false
        if (!screen.config.enabled || screen.screenUuid in active) return false
        val frame = LivePacket(pos, screen.screenUuid, session, end, video, sound, mic)
        if (!frame.validDelivery()) return false
        deliver(level, frame)
        return true
    }

    private fun deliver(level: ServerLevel, frame: LivePacket) {
        for (viewer in PlayerLookup.tracking(level, frame.pos)) {
            if (!ServerPlayNetworking.canSend(viewer, LivePacket.TYPE)) continue
            if (frame.end) {
                ServerPlayNetworking.send(viewer, frame)
                continue
            }
            val delivery = deliveries.getOrPut(viewer) { LiveDelivery() }
            val outgoing = delivery.reserve(frame) ?: continue
            viewer.connection.send(ClientboundCustomPayloadPacket(outgoing)) { delivery.complete() }
        }
    }
}
