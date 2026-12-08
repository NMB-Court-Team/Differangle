package net.astrorbits.differangle.world

import net.astrorbits.differangle.media.SpeakerChannel
import net.fabricmc.fabric.api.event.player.UseBlockCallback
import net.fabricmc.fabric.api.event.player.UseEntityCallback
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import net.minecraft.server.level.ServerPlayer
import net.minecraft.server.permissions.Permissions
import net.minecraft.world.InteractionHand
import net.minecraft.world.InteractionResult
import net.minecraft.world.entity.player.Player
import net.minecraft.world.item.ItemStack
import net.minecraft.world.item.component.CustomData
import net.minecraft.world.item.component.CustomModelData
import net.minecraft.world.level.ClipContext
import net.minecraft.world.phys.AABB

object BindingTool {
    object CycleChannel : CustomPacketPayload {
        val TYPE = CustomPacketPayload.Type<CycleChannel>(Identifier.fromNamespaceAndPath("differangle", "cycle_speaker_channel"))
        override fun type() = TYPE
    }

    fun initialize() {
        PayloadTypeRegistry.serverboundPlay().register(CycleChannel.TYPE, StreamCodec.unit(CycleChannel))
        ServerPlayNetworking.registerGlobalReceiver(CycleChannel.TYPE) { _, context ->
            val player = context.player()
            val stack = player.getItemInHand(InteractionHand.MAIN_HAND)
            if (!player.isSpectator && !player.isUsingItem && stack.item === WorldResources.bindingTool) {
                val current = channel(stack)
                val next = SpeakerChannel.entries[(current.ordinal + 1) % SpeakerChannel.entries.size]
                if (next == SpeakerChannel.ALL) stack.remove(DataComponents.CUSTOM_MODEL_DATA)
                else stack.set(DataComponents.CUSTOM_MODEL_DATA, CustomModelData(emptyList(), emptyList(), listOf(next.id), emptyList()))
                message(player, "channel", channelName(next))
            }
        }
        UseBlockCallback.EVENT.register { player, level, hand, hit ->
            val stack = player.getItemInHand(hand)
            if (player.isSpectator || stack.item !== WorldResources.bindingTool) InteractionResult.PASS
            else {
                if (!level.isClientSide) {
                    if (player.isShiftKeyDown) clear(player, stack)
                    else when (val target = level.getBlockEntity(hit.blockPos)) {
                        is SpeakerBlockEntity -> selectSpeaker(player, stack, target)
                        is ScreenBlockEntity -> push(player, stack, target)
                        else -> selectCamera(player, stack)
                    }
                }
                InteractionResult.SUCCESS
            }
        }
        UseItemCallback.EVENT.register { player, level, hand ->
            val stack = player.getItemInHand(hand)
            if (player.isSpectator || stack.item !== WorldResources.bindingTool) InteractionResult.PASS
            else {
                if (!level.isClientSide) {
                    if (player.isShiftKeyDown) clear(player, stack) else selectCamera(player, stack)
                }
                InteractionResult.SUCCESS
            }
        }
        UseEntityCallback.EVENT.register { player, level, hand, entity, _ ->
            val stack = player.getItemInHand(hand)
            if (player.isSpectator || stack.item !== WorldResources.bindingTool ||
                (!player.isShiftKeyDown && entity !is CameraEntity)) InteractionResult.PASS
            else {
                if (!level.isClientSide) {
                    if (player.isShiftKeyDown) clear(player, stack) else selectCamera(player, stack)
                }
                InteractionResult.SUCCESS
            }
        }
    }
    private fun channel(stack: ItemStack): SpeakerChannel {
        val id = stack.get(DataComponents.CUSTOM_MODEL_DATA)?.getString(0)
        return SpeakerChannel.entries.firstOrNull { it.id == id } ?: SpeakerChannel.ALL
    }
    private fun channelName(channel: SpeakerChannel) = Component.translatable("differangle.binding.channel.${channel.id}")

    private fun data(stack: ItemStack) = stack.get(DataComponents.CUSTOM_DATA)?.copyTag() ?: CompoundTag()
    private fun save(stack: ItemStack, tag: CompoundTag) { stack.set(DataComponents.CUSTOM_DATA, CustomData.of(tag)) }
    private fun message(player: Player, key: String, vararg args: Any) = player.sendOverlayMessage(Component.translatable("differangle.binding.$key", *args))
    private fun clear(player: Player, stack: ItemStack) {
        stack.remove(DataComponents.CUSTOM_DATA)
        message(player, "cleared")
    }
    private fun selectCamera(player: Player, stack: ItemStack): Boolean {
        val start = player.eyePosition
        val end = start.add(player.lookAngle.scale(player.blockInteractionRange()))
        val obstruction = player.level().clip(ClipContext(start, end, ClipContext.Block.OUTLINE, ClipContext.Fluid.NONE, player))
        val limit = start.distanceToSqr(obstruction.location)
        val camera = player.level().getEntitiesOfClass(CameraEntity::class.java, AABB(start, end).inflate(0.3))
            .mapNotNull { camera -> camera.boundingBox.inflate(0.3).clip(start, end).orElse(null)?.let { camera to start.distanceToSqr(it) } }
            .filter { it.second <= limit }.minByOrNull { it.second }?.first ?: return false
        val tag = CompoundTag()
        tag.putString("camera", camera.uuid.toString())
        tag.putString("dimension", player.level().dimension().identifier().toString())
        save(stack, tag)
        message(player, "camera", camera.customName?.string ?: camera.uuid.toString())
        return true
    }
    private fun bindings(tag: CompoundTag): List<SpeakerBinding> = tag.read("speakers", SpeakerBinding.LIST_CODEC).orElseGet {
        SpeakerBinding.legacy { index ->
            ScreenConfig.uuid(tag.getStringOr("speaker_$index", ""))?.let {
                SpeakerBinding(it, BlockPos.of(tag.getLongOr("pos_$index", 0L)))
            }
        }
    }.distinctBy { it.uuid }
    private fun selectSpeaker(player: Player, stack: ItemStack, speaker: SpeakerBlockEntity) {
        val old = data(stack)
        val dimension = player.level().dimension().identifier().toString()
        val selected = if (old.getStringOr("dimension", "") == dimension) bindings(old).toMutableList() else mutableListOf()
        val binding = SpeakerBinding(speaker.speakerUuid, speaker.blockPos, channel(stack))
        val index = selected.indexOfFirst { it.uuid == binding.uuid }
        if (index < 0) selected.add(binding)
        else {
            if (selected[index] == binding) {
                message(player, "duplicate")
                return
            }
            selected[index] = binding
        }
        val tag = CompoundTag()
        tag.putString("dimension", dimension)
        tag.store("speakers", SpeakerBinding.LIST_CODEC, selected)
        save(stack, tag)
        message(player, "speaker", channelName(binding.channel), selected.size)
    }
    private fun push(player: Player, stack: ItemStack, screen: ScreenBlockEntity) {
        val tag = data(stack)
        val camera = ScreenConfig.uuid(tag.getStringOr("camera", ""))
        val speakers = bindings(tag)
        if (camera == null && speakers.isEmpty()) return
        if ((player as? ServerPlayer)?.permissions()?.hasPermission(Permissions.COMMANDS_GAMEMASTER) != true) {
            message(player, "permission"); return
        }
        if (tag.getStringOr("dimension", "") != player.level().dimension().identifier().toString()) {
            message(player, "dimension"); return
        }
        if (camera != null) screen.configure(screen.config.copy(cameraUuid = camera)) else screen.bindSpeakers(speakers)
        message(player, "applied")
    }
}
