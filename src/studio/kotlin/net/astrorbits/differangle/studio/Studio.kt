package net.astrorbits.differangle.studio

import com.mojang.blaze3d.platform.InputConstants
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import net.astrorbits.differangle.client.media.LiveClient
import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import org.lwjgl.glfw.GLFW
import org.slf4j.LoggerFactory
import java.util.UUID
import javax.sound.sampled.Mixer

class Studio : ClientModInitializer {
    override fun onInitializeClient() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        LiveClient.openStudio = { entity, parent -> Minecraft.getInstance().gui.setScreen(StudioScreen(entity, parent)) }
        LiveClient.rejected = { stop("这个屏幕已有主播", false) }
        val stopKey = KeyMappingHelper.registerKeyMapping(KeyMapping("key.differangle.stop_live",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, KeyMapping.Category.MISC))
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            while (stopKey.consumeClick()) stop()
            tick(client)
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ -> stop(notify = false) }
        ClientLifecycleEvents.CLIENT_STOPPING.register { stop(notify = false) }
        Runtime.getRuntime().addShutdownHook(Thread { capture?.close() })
    }

    companion object {
        private val logger = LoggerFactory.getLogger("Differangle")
        @Volatile var capture: Capture? = null
            private set
        private var target: ScreenBlockEntity? = null
        private lateinit var base: LivePacket
        private var ticks = 0
        var device: Mixer.Info? = null
        var message = ""

        fun start(entity: ScreenBlockEntity, source: Source?, original: Boolean, mic: Boolean) {
            if (capture != null) return
            if (!entity.config.enabled || entity.isRemoved) { message = "请先启用屏幕"; return }
            if (!ClientPlayNetworking.canSend(LivePacket.TYPE)) { message = "服务端不支持直播"; return }
            if (source == null && !mic) { message = "请选择画面或开启麦克风"; return }
            val input = try {
                Capture(source, original)
            } catch (failure: Exception) {
                logger.warn("[studio] failed to launch FFmpeg", failure)
                message = "无法启动 FFmpeg，请检查安装路径"
                return
            }
            if (mic && !switchMic(input, true)) {
                input.close()
                return
            }
            message = ""
            ticks = 0
            base = LivePacket(entity.blockPos, entity.screenUuid, UUID.randomUUID(), false)
            LiveClient.publishing = base.session
            target = entity
            capture = input
        }

        fun switchMic(input: Capture, enabled: Boolean): Boolean = try {
            input.microphone(enabled, device)
            message = ""
            true
        } catch (failure: Exception) {
            logger.warn("[studio] failed to open microphone", failure)
            message = "麦克风不可用，请检查设备和系统权限"
            false
        }

        private fun tick(client: Minecraft) {
            val input = capture ?: return
            val entity = target ?: return
            if (client.level !== entity.level || entity.isRemoved || !entity.config.enabled || entity.screenUuid != base.screen ||
                client.player?.permissions()?.hasPermission(Permissions.COMMANDS_GAMEMASTER) != true) {
                stop("屏幕不可用或没有直播权限")
                return
            }
            input.problem?.let { stop(it); return }
            val window = input.source as? Source.Window
            if (window != null && !User32.INSTANCE.IsWindow(WinDef.HWND(Pointer(window.hwnd)))) {
                stop("共享窗口已关闭")
                return
            }
            if (input.ended && input.frames.get() == null) { stop("播放结束"); return }
            ClientPlayNetworking.send(input.next(base))
            if (ticks++ % 20 == 0) client.player?.sendOverlayMessage(Component.literal(
                if (input.micOn) "● 直播中　麦克风已开启" else "● 直播中　麦克风已关闭"))
        }

        fun stop(reason: String = "直播已结束", notify: Boolean = true) {
            val input = capture ?: return
            capture = null
            target = null
            LiveClient.publishing = null
            input.close()
            message = reason
            if (notify && Minecraft.getInstance().connection != null) {
                ClientPlayNetworking.send(base.stop())
                Minecraft.getInstance().player?.sendOverlayMessage(Component.literal(message))
            }
        }
    }
}
