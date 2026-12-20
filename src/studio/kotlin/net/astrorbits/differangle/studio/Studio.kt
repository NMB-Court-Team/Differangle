package net.astrorbits.differangle.studio

import com.mojang.blaze3d.platform.InputConstants
import net.astrorbits.differangle.client.media.LiveClient
import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveQuality
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.fabricmc.api.ClientModInitializer
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientLifecycleEvents
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents
import net.fabricmc.fabric.api.client.keymapping.v1.KeyMappingHelper
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.network.chat.Component
import net.minecraft.server.permissions.Permissions
import org.lwjgl.glfw.GLFW
import org.slf4j.LoggerFactory
import java.util.Properties
import java.util.UUID
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

class Studio : ClientModInitializer {
    override fun onInitializeClient() {
        if (!System.getProperty("os.name").startsWith("Windows")) return
        loadSettings()
        LiveClient.openStudio = { entity, parent -> Minecraft.getInstance().gui.setScreen(StudioScreen(entity, parent)) }
        LiveClient.rejected = { stop("这个屏幕已有主播", false) }
        val stopKey = KeyMappingHelper.registerKeyMapping(KeyMapping("key.differangle.stop_live",
            InputConstants.Type.KEYSYM, GLFW.GLFW_KEY_F8, KeyMapping.Category.MISC))
        ClientTickEvents.END_CLIENT_TICK.register { client ->
            while (stopKey.consumeClick()) stop()
            tick(client)
        }
        ClientPlayConnectionEvents.DISCONNECT.register { _, _ ->
            stop(notify = false)
            selections.clear()
        }
        ClientLifecycleEvents.CLIENT_STOPPING.register { stop(notify = false); saveSettings() }
        Runtime.getRuntime().addShutdownHook(Thread { capture?.close() })
    }

    companion object {
        class Selection {
            var source: Source? = null
                set(value) {
                    if (field != value) original = value is Source.Video && videoSound
                    field = value
                }
            var original = false
        }

        private val selections = mutableMapOf<UUID, Selection>()
        fun selection(screen: UUID) = selections.getOrPut(screen) { Selection() }

        private val logger = LoggerFactory.getLogger("Differangle")
        @Volatile var capture: Capture? = null
            private set
        internal var target: ScreenBlockEntity? = null
            private set
        private lateinit var base: LivePacket
        private var ticks = 0
        var device: Mixer.Info? = null
            private set
        var micEnabled = false
        var videoSound = true
        var originalLevel = 100
        var micLevel = 100
        var quality = LiveQuality.HIGH
        private val settings get() = FabricLoader.getInstance().configDir.resolve("differangle/studio.properties").toFile()
        var message = ""

        fun devices() = AudioSystem.getMixerInfo().filter { info ->
            AudioSystem.getMixer(info).targetLineInfo.any { it.lineClass == TargetDataLine::class.java }
        }

        private fun loadSettings() {
            if (!settings.isFile) return
            runCatching {
                val values = Properties().apply { settings.inputStream().use { load(it) } }
                quality = LiveQuality.entries.firstOrNull { it.name == values.getProperty("quality") } ?: LiveQuality.HIGH
                originalLevel = values.getProperty("original")?.toIntOrNull()?.coerceIn(0, 200) ?: 100
                micLevel = values.getProperty("mic")?.toIntOrNull()?.coerceIn(0, MicrophoneGain.MAX_PERCENT) ?: 100
                videoSound = values.getProperty("videoSound")?.toBooleanStrictOrNull() ?: true
                val savedDevice = values.getProperty("device")
                device = savedDevice?.let { name -> devices().firstOrNull { it.name == name } }
                if (savedDevice != null && device == null) {
                    message = "未找到上次选择的麦克风，请重新选择输入设备"
                } else {
                    micEnabled = values.getProperty("micEnabled").toBoolean()
                }
            }.onFailure { logger.warn("[studio] failed to load preferences", it) }
        }

        fun saveSettings() {
            runCatching {
                val values = Properties()
                values.setProperty("quality", quality.name)
                values.setProperty("original", originalLevel.toString())
                values.setProperty("mic", micLevel.toString())
                values.setProperty("micEnabled", micEnabled.toString())
                values.setProperty("videoSound", videoSound.toString())
                device?.let { values.setProperty("device", it.name) }
                settings.parentFile.mkdirs()
                settings.outputStream().use { values.store(it, null) }
            }.onFailure { logger.warn("[studio] failed to save preferences", it) }
        }

        fun start(entity: ScreenBlockEntity, source: Source?, original: Boolean, mic: Boolean) {
            if (capture != null) return
            if (!entity.config.enabled || entity.isRemoved) { message = "请先启用屏幕"; return }
            if (!ClientPlayNetworking.canSend(LivePacket.TYPE)) { message = "服务端不支持直播"; return }
            if (source == null && !mic) { message = "请选择画面或开启麦克风"; return }
            if (source is Source.Video) {
                if (!source.file.isFile) { message = "视频文件不存在，请重新选择"; return }
                if (!FabricLoader.getInstance().isModLoaded("watermedia")) {
                    message = "播放本地视频需要 WaterMedia 和 WaterMedia Binaries"
                    return
                }
                val ready = try {
                    org.watermedia.api.codecs.CodecsAPI.ffmpegLoaded()
                } catch (failure: LinkageError) {
                    logger.warn("[studio] failed to load WaterMedia codecs", failure)
                    false
                }
                if (!ready) {
                    message = "WaterMedia 解码器未加载，请检查 Binaries 和编解码设置"
                    return
                }
            } else if (source != null && !WindowsAudio.available) {
                message = "当前版本未包含 Windows 画面采集程序"
                return
            }
            if (source is Source.Window && (source.pid == 0L || WindowsAudio.windowPid(source.hwnd) != source.pid)) {
                message = "窗口已关闭，请重新选择"
                return
            }
            val input = try {
                Capture(source, quality, original)
            } catch (failure: Exception) {
                logger.warn("[studio] failed to start capture", failure)
                message = "无法启动采集，请检查客户端日志"
                return
            }
            if (mic && !switchMic(input, true)) {
                input.close()
                return
            }
            message = ""
            if (original && (source is Source.Window || source is Source.Desktop)) switchSound(input, true)
            ticks = 0
            base = LivePacket(entity.blockPos, entity.screenUuid, UUID.randomUUID(), false)
            LiveClient.publishing = base.session
            LiveClient.publishingScreen = base.screen
            LiveClient.monitorOriginal = source is Source.Video
            target = entity
            capture = input
        }

        fun selectDevice(next: Mixer.Info?) {
            val previous = device
            if (previous == next) return
            device = next
            val input = capture ?: return
            if (!input.micOn || switchMic(input, true)) return
            device = previous
            if (switchMic(input, true)) message = "无法切换麦克风，已恢复原设备"
            else if (input.source == null) stop("麦克风不可用，直播已结束")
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

        fun switchSound(input: Capture, enabled: Boolean) {
            try {
                input.setSound(enabled)
                message = ""
            } catch (failure: Exception) {
                logger.warn("[studio] failed to start application audio", failure)
                message = "无法采集应用声音，已关闭原声"
            }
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
            if (input.audioFailed) {
                input.setSound(false)
                message = "系统不支持或已中断声音采集，画面仍在直播"
                client.player?.sendSystemMessage(Component.literal(message))
            }
            val window = input.source as? Source.Window
            if (window != null && WindowsAudio.windowPid(window.hwnd) != window.pid) {
                stop("共享窗口已关闭")
                return
            }
            if (input.ended) { stop("播放结束"); return }
            for (frame in input.next(base, originalLevel, micLevel)) {
                for (part in frame.split()) ClientPlayNetworking.send(part)
            }
            if (ticks++ % 20 == 0) {
                val state = if (input.paused) "视频已暂停" else "直播中"
                val mic = if (input.micOn) "麦克风已开启" else "麦克风已关闭"
                client.player?.sendOverlayMessage(Component.literal("● $state　$mic"))
            }
        }

        fun stop(reason: String = "直播已结束", notify: Boolean = true) {
            val input = capture ?: return
            selection(base.screen).apply {
                source = input.source
                original = input.original
            }
            micEnabled = input.micOn
            if (input.source is Source.Video) videoSound = input.original
            capture = null
            target = null
            LiveClient.publishing = null
            LiveClient.publishingScreen = null
            input.close()
            saveSettings()
            message = reason
            if (Minecraft.getInstance().connection != null) {
                if (notify && ClientPlayNetworking.canSend(LivePacket.TYPE)) ClientPlayNetworking.send(base.stop())
                Minecraft.getInstance().player?.sendOverlayMessage(Component.literal(message))
            }
        }
    }
}
