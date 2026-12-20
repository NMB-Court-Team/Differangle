package net.astrorbits.differangle.studio

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import net.astrorbits.differangle.client.media.LiveClient
import net.astrorbits.differangle.client.world.OptionButton
import net.astrorbits.differangle.client.world.WorldClient
import net.astrorbits.differangle.client.world.cycle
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
    private val selection = Studio.selection(entity.screenUuid)
    var source: Source?
        get() = selection.source
        set(value) {
            selection.source = value
            if (width > 0) rebuildWidgets()
        }
    private data class Choice(val name: String, val select: () -> Unit)
    private var choices: List<Choice>? = null
    private var choiceTitle = ""
    private var page = 0
    private var running = false
    private var sendingSound = false
    private var audioStatus = ""
    private var lastSample = System.nanoTime()
    private var sample: Pair<Int, Int>? = null
    private var frameRate = ""

    override fun init() {
        val left = width / 2 - 150
        val input = Studio.capture
        running = input != null
        sendingSound = input?.original == true
        audioStatus = audioStatus(input)
        fun button(text: String, x: Int, y: Int, w: Int, enabled: Boolean = true, action: () -> Unit) {
            addRenderableWidget(Button.builder(Component.literal(text)) {
                action()
                if (minecraft.gui.screen() === this) rebuildWidgets()
            }.bounds(left + x, y, w, 20).build()).active = enabled
        }
        fun toggle(text: String, y: Int, enabled: Boolean = true, action: () -> Unit) {
            addRenderableWidget(OptionButton(left, y, 96, { Component.literal(text) }) {
                action()
                rebuildWidgets()
            }).active = enabled
        }
        choices?.let { list ->
            list.drop(page * 6).take(6).forEachIndexed { i, (name, select) ->
                button(name, 0, 43 + i * 23, 300) { choices = null; select() }
            }
            button("上一页", 0, 192, 96, page > 0) { page-- }
            button("返回", 102, 192, 96) { choices = null }
            button("下一页", 204, 192, 96, list.size > (page + 1) * 6) { page++ }
            return
        }
        button("选择视频", 0, 42, 72, !running) {
            TinyFileDialogs.tinyfd_openFileDialog("选择本地视频", "", null, null, false)?.let {
                val file = File(it)
                if (file.isFile) selection.source = Source.Video(file)
            }
        }
        button("共享桌面", 76, 42, 72, !running) {
            page = 0
            choiceTitle = "选择要共享的内容"
            choices = buildList {
                User32.INSTANCE.EnumDisplayMonitors(null, null, { monitor, _, rect, _ ->
                    val label = "显示器 ${size + 1}　${rect.right - rect.left} × ${rect.bottom - rect.top}　位置 (${rect.left}, ${rect.top})"
                    val desktop = Source.Desktop(Pointer.nativeValue(monitor.pointer), label)
                    add(Choice(label) { selection.source = desktop })
                    1
                }, null)
            }
        }
        button("选择窗口", 152, 42, 72, !running) {
            page = 0
            choiceTitle = "选择要共享的内容"
            choices = buildList {
                User32.INSTANCE.EnumWindows({ hwnd, _ ->
                    if (User32.INSTANCE.IsWindowVisible(hwnd)) {
                        val name = CharArray(512)
                        User32.INSTANCE.GetWindowText(hwnd, name, name.size)
                        val title = Native.toString(name)
                        if (title.isNotBlank()) {
                            val window = Source.Window(Pointer.nativeValue(hwnd.pointer), title)
                            add(Choice(title) { selection.source = window })
                        }
                    }
                    true
                }, null)
            }
        }
        button("仅麦克风", 228, 42, 72, !running) { selection.source = null; Studio.micEnabled = true }
        val current = if (input != null) input.source else source
        val video = current is Source.Video
        addRenderableWidget(OptionButton(left, 67, 300, {
            val q = Studio.quality
            Component.literal("画质　${q.width} × ${q.height}　${q.fps} FPS")
        }) { Studio.quality = Studio.quality.cycle(it) }).active = !running
        button("输入设备　" + (Studio.device?.name ?: "系统默认"), 0, 95, 300) {
            page = 0
            choiceTitle = "当前输入设备　" + (Studio.device?.name ?: "系统默认")
            choices = buildList {
                add(Choice("系统默认") { Studio.selectDevice(null) })
                Studio.devices().forEach { device ->
                    add(Choice(device.name) { Studio.selectDevice(device) })
                }
            }
        }
        toggle("麦克风" + state(input?.micOn ?: Studio.micEnabled), 120) {
            if (input == null) Studio.micEnabled = !Studio.micEnabled
            else if (input.micOn && input.source == null) {
                Studio.switchMic(input, false)
                Studio.stop()
            } else Studio.switchMic(input, !input.micOn)
        }
        addRenderableWidget(Level(left + 102, 120, Studio.micLevel, MicrophoneGain.MAX_PERCENT) { Studio.micLevel = it })
        val ownWindow = current is Source.Window && current.pid == ProcessHandle.current().pid()
        val allowSound = video || current != null && !ownWindow && WindowsAudio.available
        val soundLabel = when (current) {
            is Source.Desktop -> "系统声音"
            is Source.Window -> "应用声音"
            else -> "视频原声"
        }
        toggle(soundLabel + state(input?.original ?: selection.original), 145, allowSound) {
            if (input == null) {
                selection.original = !selection.original
                if (video) Studio.videoSound = selection.original
            } else Studio.switchSound(input, !input.original)
        }
        addRenderableWidget(Level(left + 102, 145, Studio.originalLevel) { Studio.originalLevel = it }).active = allowSound
        val pause = running && video
        if (pause && input != null) button(if (input.paused) "继续播放" else "暂停视频", 0, 183, 96) {
            input.paused = !input.paused
        }
        button(if (running) "结束直播" else "开始直播", if (pause) 102 else 0, 183, if (pause) 96 else 198) {
            if (running) Studio.stop() else Studio.start(entity, source, selection.original, Studio.micEnabled)
        }
        button("返回", 204, 183, 96) { onClose() }
    }

    private class Level(x: Int, y: Int, initial: Int, val maximum: Int = 200, val change: (Int) -> Unit) :
        AbstractSliderButton(x, y, 198, 20, Component.empty(), initial.toDouble() / maximum) {
        init { updateMessage() }
        override fun applyValue() = change((value * maximum).roundToInt())
        override fun updateMessage() { message = Component.literal("音量　${(value * maximum).roundToInt()}%") }
    }

    private fun audioStatus(input: Capture?): String {
        val screen = Studio.target ?: entity
        val media = screen.config.media
        val speakers = screen.speakers
        val route = if (speakers.isEmpty()) "基座发声" else {
            val available = speakers.count { WorldClient.speakerAvailable(screen, it) }
            "音响 $available/${speakers.size} 本机可用"
        }
        val volume = if (media.audioEnabled) "屏幕音量 ${(media.volume * 100).roundToInt()}%" else "屏幕已静音"
        val mic = if (input?.micOn == true) "　麦克风发送 ${input.micLevelDb?.let { "$it dBFS" } ?: "静音"}" else ""
        return "$route　$volume$mic"
    }

    private fun state(enabled: Boolean) = if (enabled) "　开" else "　关"
    override fun tick() {
        val input = Studio.capture
        audioStatus = audioStatus(input)
        val counts = if (input?.source != null && !input.paused)
            Studio.target?.let { LiveClient.videoCounts(it.screenUuid.toString()) } else null
        val now = System.nanoTime()
        val elapsed = now - lastSample
        val previous = sample
        if (counts == null || previous == null || elapsed >= 1_000_000_000L) {
            frameRate = if (counts == null || previous == null || counts.first < previous.first) "" else {
                val receive = ((counts.first - previous.first) * 1e9 / elapsed).roundToInt()
                val show = ((counts.second - previous.second) * 1e9 / elapsed).roundToInt()
                "　本机接收 $receive　显示 $show FPS"
            }
            sample = counts
            lastSample = now
        }
        if (running != (Studio.capture != null) || sendingSound != (Studio.capture?.original == true)) rebuildWidgets()
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partial: Float) {
        graphics.fill(0, 0, width, height, 0xE6101418.toInt())
        val left = width / 2 - 150
        fun text(value: String, y: Int, color: Int = 0xFFD4DADF.toInt()) =
            graphics.text(font, font.plainSubstrByWidth(value, 300), left, y, color)
        text(if (running) "● 直播中　来源：本地$frameRate" else "直播控制台", 9, if (running) 0xFF68F5AD.toInt() else -1)
        if (choices != null) text(if (choices.isNullOrEmpty()) "没有可用来源" else choiceTitle, 26)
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
                (current is Source.Desktop || current is Source.Window) && !WindowsAudio.available -> "当前版本未包含 Windows 画面和声音采集程序"
                current is Source.Desktop -> "开启系统声音会分享除本游戏外的所有应用声音"
                current is Source.Window && current.pid == ProcessHandle.current().pid() -> "共享本游戏时禁用应用声音，避免回声"
                current is Source.Window -> "开启应用声音会分享该进程及子进程的声音"
                current is Source.Video && input != null -> {
                    val seconds = input.fileTicks / 20
                    val state = if (input.paused) "视频已暂停" else "正在播放"
                    val track = when (input.hasAudioTrack) {
                        true -> "有音轨"
                        false -> "无可用音轨"
                        null -> "正在读取音轨"
                    }
                    "$state　${seconds / 60}:${(seconds % 60).toString().padStart(2, '0')}　$track"
                }
                current is Source.Video -> "暂停视频时仍可使用麦克风"
                else -> "主播不会听到自己的麦克风回放"
            }, 170)
            text(audioStatus, 209)
            text(Studio.message, 223, 0xFFFFBE72.toInt())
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
