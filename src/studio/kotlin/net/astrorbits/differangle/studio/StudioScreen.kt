package net.astrorbits.differangle.studio

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import net.astrorbits.differangle.media.LiveQuality
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.lwjgl.util.tinyfd.TinyFileDialogs
import java.io.File
import kotlin.math.roundToInt

class StudioScreen(private val entity: ScreenBlockEntity, private val parent: Screen) :
    Screen(Component.literal("直播控制台")) {
    var source: Source? = null
        set(value) {
            field = value
            original = value is Source.Video
            if (width > 0) rebuildWidgets()
        }
    private var mic = false
    private var original = false
    private var choices: List<Pair<String, Source>>? = null
    private var page = 0
    private var running = false
    private var sendingSound = false

    override fun init() {
        val left = width / 2 - 150
        val input = Studio.capture
        running = input != null
        sendingSound = input?.original == true
        fun button(text: String, x: Int, y: Int, w: Int, enabled: Boolean = true, action: () -> Unit) {
            addRenderableWidget(Button.builder(Component.literal(font.plainSubstrByWidth(text, w - 8))) {
                action()
                if (minecraft.gui.screen() === this) rebuildWidgets()
            }.bounds(left + x, y, w, 20).build()).active = enabled
        }
        choices?.let { list ->
            list.drop(page * 6).take(6).forEachIndexed { i, (name, selected) ->
                button(name, 0, 43 + i * 23, 300) { choices = null; source = selected }
            }
            button("上一页", 0, 192, 96, page > 0) { page-- }
            button("返回", 102, 192, 96) { choices = null }
            button("下一页", 204, 192, 96, list.size > (page + 1) * 6) { page++ }
            return
        }
        button("选择视频", 0, 42, 72, !running) {
            TinyFileDialogs.tinyfd_openFileDialog("选择本地视频", "", null, null, false)?.let {
                val file = File(it)
                if (file.isFile) source = Source.Video(file)
            }
        }
        button("共享桌面", 76, 42, 72, !running) {
            page = 0
            choices = buildList {
                User32.INSTANCE.EnumDisplayMonitors(null, null, { monitor, _, rect, _ ->
                    val label = "显示器 ${size + 1}　${rect.right - rect.left} × ${rect.bottom - rect.top}　位置 (${rect.left}, ${rect.top})"
                    add(label to Source.Desktop(Pointer.nativeValue(monitor.pointer), label))
                    1
                }, null)
            }
        }
        button("选择窗口", 152, 42, 72, !running) {
            page = 0
            choices = buildList {
                User32.INSTANCE.EnumWindows({ hwnd, _ ->
                    if (User32.INSTANCE.IsWindowVisible(hwnd)) {
                        val name = CharArray(512)
                        User32.INSTANCE.GetWindowText(hwnd, name, name.size)
                        val title = Native.toString(name)
                        if (title.isNotBlank()) add(title to Source.Window(Pointer.nativeValue(hwnd.pointer), title))
                    }
                    true
                }, null)
            }
        }
        button("仅麦克风", 228, 42, 72, !running) { source = null; mic = true }
        val current = if (input != null) input.source else source
        val video = current is Source.Video
        val q = Studio.quality
        button("画质　${q.width} × ${q.height}　${q.fps} FPS", 0, 67, 300, !running) {
            Studio.quality = LiveQuality.entries[(q.ordinal + 1) % LiveQuality.entries.size]
        }
        button("输入设备　" + (Studio.device?.name ?: "系统默认"), 0, 95, 300, input?.micOn != true) {
            val devices = Studio.devices()
            Studio.device = devices.getOrNull(devices.indexOf(Studio.device) + 1)
        }
        button("麦克风" + state(input?.micOn ?: mic), 0, 120, 96) {
            if (input == null) mic = !mic
            else if (input.micOn && input.source == null) Studio.stop()
            else Studio.switchMic(input, !input.micOn)
        }
        addRenderableWidget(Level(left + 102, 120, Studio.micLevel) { Studio.micLevel = it })
        val ownWindow = current is Source.Window && current.pid == ProcessHandle.current().pid()
        val allowSound = video || current != null && !ownWindow && WindowsAudio.available
        val soundLabel = when (current) {
            is Source.Desktop -> "系统声音"
            is Source.Window -> "应用声音"
            else -> "视频原声"
        }
        button(soundLabel + state(input?.original ?: original), 0, 145, 96, allowSound) {
            if (input == null) original = !original else Studio.switchSound(input, !input.original)
        }
        addRenderableWidget(Level(left + 102, 145, Studio.originalLevel) { Studio.originalLevel = it }).active = allowSound
        val pause = running && video
        if (pause && input != null) button(if (input.paused) "继续播放" else "暂停视频", 0, 183, 96) {
            input.paused = !input.paused
        }
        button(if (running) "结束直播" else "开始直播", if (pause) 102 else 0, 183, if (pause) 96 else 198) {
            if (running) Studio.stop() else {
                Studio.start(entity, source, original, mic)
                if (Studio.capture != null) {
                    mic = false
                    if (!video) original = false
                }
            }
        }
        button("返回", 204, 183, 96) { onClose() }
    }

    private class Level(x: Int, y: Int, initial: Int, val change: (Int) -> Unit) :
        AbstractSliderButton(x, y, 198, 20, Component.empty(), initial / 200.0) {
        init { updateMessage() }
        override fun applyValue() = change((value * 200).roundToInt())
        override fun updateMessage() { message = Component.literal("音量　${(value * 200).roundToInt()}%") }
    }

    private fun state(enabled: Boolean) = if (enabled) "　开" else "　关"
    override fun tick() {
        if (running != (Studio.capture != null) || sendingSound != (Studio.capture?.original == true)) rebuildWidgets()
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partial: Float) {
        graphics.fill(0, 0, width, height, 0xE6101418.toInt())
        val left = width / 2 - 150
        fun text(value: String, y: Int, color: Int = 0xFFD4DADF.toInt()) =
            graphics.text(font, font.plainSubstrByWidth(value, 300), left, y, color)
        text(if (running) "● 直播中" else "直播控制台", 9, if (running) 0xFF68F5AD.toInt() else -1)
        if (choices != null) text(if (choices.isNullOrEmpty()) "没有可用来源" else "选择要共享的内容", 26)
        else {
            val current = if (running) Studio.capture?.source else source
            text(when (current) {
                is Source.Video -> "视频　" + current.file.name
                is Source.Window -> "窗口　" + current.title
                is Source.Desktop -> current.label
                null -> "未选择画面，可单独开启麦克风"
            }, 26)
            val input = Studio.capture
            text(when {
                (current is Source.Desktop || current is Source.Window) && !WindowsAudio.available -> "当前版本未包含 Windows 声音采集程序"
                current is Source.Desktop -> "开启系统声音会分享除本游戏外的所有应用声音"
                current is Source.Window && current.pid == ProcessHandle.current().pid() -> "共享本游戏时禁用应用声音，避免回声"
                current is Source.Window -> "开启应用声音会分享该进程及子进程的声音"
                current is Source.Video && input != null -> {
                    val seconds = input.fileTicks / 20
                    val state = if (input.paused) "视频已暂停" else "正在播放"
                    "$state　${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}"
                }
                current is Source.Video -> "暂停视频时仍可使用麦克风"
                else -> "主播不会听到自己的麦克风回放"
            }, 170)
            text(Studio.message, 211, 0xFFFFBE72.toInt())
        }
        super.extractRenderState(graphics, mouseX, mouseY, partial)
    }

    override fun onClose() {
        if (choices != null) {
            choices = null
            rebuildWidgets()
        } else {
            Studio.saveSettings()
            minecraft.gui.setScreen(parent)
        }
    }
    override fun isPauseScreen() = false
}
