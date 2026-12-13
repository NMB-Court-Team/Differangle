package net.astrorbits.differangle.studio

import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.minecraft.client.gui.GuiGraphicsExtractor
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.screens.Screen
import net.minecraft.network.chat.Component
import org.lwjgl.util.tinyfd.TinyFileDialogs
import java.io.File
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.TargetDataLine

class StudioScreen(private val entity: ScreenBlockEntity, private val parent: Screen) :
    Screen(Component.literal("直播控制台")) {
    var source: Source? = null
        set(value) {
            field = value
            if (width > 0) rebuildWidgets()
        }
    private var mic = false
    private var original = true
    private var windows: List<Source.Window>? = null
    private var page = 0
    private var running = false
    private val devices = AudioSystem.getMixerInfo().filter { info ->
        AudioSystem.getMixer(info).targetLineInfo.any { it.lineClass == TargetDataLine::class.java }
    }

    override fun init() {
        val left = width / 2 - 150
        val input = Studio.capture
        running = input != null
        fun button(text: String, x: Int, y: Int, w: Int, enabled: Boolean = true, action: () -> Unit) {
            addRenderableWidget(Button.builder(Component.literal(font.plainSubstrByWidth(text, w - 8))) {
                action()
                if (minecraft.gui.screen() === this) rebuildWidgets()
            }.bounds(left + x, y, w, 20).build()).active = enabled
        }
        windows?.let { list ->
            list.drop(page * 6).take(6).forEachIndexed { i, window ->
                button(window.title, 0, 43 + i * 23, 300) { source = window; windows = null }
            }
            button("上一页", 0, 192, 96, page > 0) { page-- }
            button("返回", 102, 192, 96) { windows = null }
            button("下一页", 204, 192, 96, list.size > (page + 1) * 6) { page++ }
            return
        }
        button("选择视频", 0, 42, 96, !running) {
            TinyFileDialogs.tinyfd_openFileDialog("选择本地视频", "", null, null, false)?.let {
                val file = File(it)
                if (file.isFile) source = Source.Video(file)
            }
        }
        button("共享主屏幕", 102, 42, 96, !running) { source = Source.Desktop }
        button("选择窗口", 204, 42, 96, !running) {
            page = 0
            windows = buildList {
                User32.INSTANCE.EnumWindows({ hwnd, _ ->
                    if (User32.INSTANCE.IsWindowVisible(hwnd)) {
                        val name = CharArray(512)
                        User32.INSTANCE.GetWindowText(hwnd, name, name.size)
                        val title = Native.toString(name)
                        if (title.isNotBlank()) add(Source.Window(Pointer.nativeValue(hwnd.pointer), title))
                    }
                    true
                }, null)
            }
        }
        button("仅麦克风", 0, 69, 146, !running) { source = null; mic = true }
        button("视频原声" + state(original), 154, 69, 146, !running && source is Source.Video) { original = !original }
        button("输入设备　" + (Studio.device?.name ?: "系统默认"), 0, 109, 300, !running) {
            Studio.device = devices.getOrNull(devices.indexOf(Studio.device) + 1)
        }
        button("麦克风" + state(input?.micOn ?: mic), 0, 134, 300) {
            if (input == null) mic = !mic
            else if (input.micOn && input.source == null) Studio.stop()
            else Studio.switchMic(input, !input.micOn)
        }
        button(if (running) "结束直播" else "开始直播", 0, 184, 146) {
            if (running) Studio.stop() else Studio.start(entity, source, original, mic)
        }
        button("返回", 154, 184, 146) { onClose() }
    }

    private fun state(enabled: Boolean) = if (enabled) "　开" else "　关"
    override fun tick() {
        if (running != (Studio.capture != null)) rebuildWidgets()
    }

    override fun extractRenderState(graphics: GuiGraphicsExtractor, mouseX: Int, mouseY: Int, partial: Float) {
        graphics.fill(0, 0, width, height, 0xE6101418.toInt())
        val left = width / 2 - 150
        fun text(value: String, y: Int, color: Int = 0xFFD4DADF.toInt()) =
            graphics.text(font, font.plainSubstrByWidth(value, 300), left, y, color)
        text(if (running) "● 直播中" else "直播控制台", 9, if (running) 0xFF68F5AD.toInt() else -1)
        if (windows != null) text("请选择要共享的窗口", 26)
        else {
            val current = if (running) Studio.capture?.source else source
            text(when (current) {
                is Source.Video -> "视频　" + current.file.name
                is Source.Window -> "窗口　" + current.title
                Source.Desktop -> "将共享主屏幕上的全部内容"
                null -> "未选择画面，可单独开启麦克风"
            }, 26)
            text("音频输入", 96)
            text(if (current is Source.Video) "视频原声与麦克风独立发送" else "桌面和窗口仅共享画面", 164)
            text(Studio.message, 211, 0xFFFFBE72.toInt())
        }
        super.extractRenderState(graphics, mouseX, mouseY, partial)
    }

    override fun onClose() = minecraft.gui.setScreen(parent)
    override fun isPauseScreen() = false
}
