package net.astrorbits.differangle.studio

import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveQuality
import org.slf4j.LoggerFactory
import java.io.File
import java.nio.ByteBuffer
import java.util.concurrent.ArrayBlockingQueue
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

sealed interface Source {
    data class Video(val file: File) : Source
    data class Window(val hwnd: Long, val title: String, val pid: Long = WindowsAudio.windowPid(hwnd)) : Source
    data class Desktop(val handle: Long, val label: String) : Source
}

class Capture(val source: Source?, val quality: LiveQuality, original: Boolean) : AutoCloseable {
    var original = source is Source.Video && original
        private set
    private var loopback: WindowsAudio? = null
    val audioFailed get() = loopback?.failed == true
    @Volatile var hasAudioTrack: Boolean? = null
        private set
    private val frames = ArrayBlockingQueue<StudioFrame>(3)
    private val voice = ArrayBlockingQueue<ByteArray>(6)
    private var bufferingVoice = true
    private var microphoneGain = MicrophoneGain()
    val micLevelDb get() = microphoneGain.levelDb
    private var graphics: Process? = null
    private var worker: Thread? = null
    @Volatile private var line: TargetDataLine? = null
    @Volatile private var videoDone = false
    private var lastFrame = byteArrayOf()
    private var heartbeat = 0
    var paused = false
    var fileTicks = 0L
        private set
    val ended get() = videoDone && problem == null && frames.isEmpty()
    @Volatile var problem: String? = null
        private set
    @Volatile private var closed = false
    val micOn get() = line != null

    init {
        if (source != null) {
            if (source !is Source.Video) {
                val target = when (source) {
                    is Source.Desktop -> listOf(source.handle.toString(), "monitor", "0")
                    is Source.Window -> listOf(source.hwnd.toString(), "window", source.pid.toString())
                }
                graphics = ProcessBuilder(listOf(WindowsAudio.executable, ProcessHandle.current().pid().toString()) +
                    target + listOf(quality.width.toString(), quality.height.toString(), quality.fps.toString()))
                    .redirectError(ProcessBuilder.Redirect.INHERIT).start()
            }
            worker = Thread.ofPlatform().daemon().name("Differangle Studio frames").start {
                try {
                    StudioFrames(quality).use { encoder ->
                        if (source is Source.Video) {
                            WaterMediaFile(source.file, quality).read(encoder, { hasAudioTrack = it }, frames::put)
                        } else {
                            readGraphics(encoder, checkNotNull(graphics))
                        }
                    }
                } catch (failure: Throwable) {
                    if (!closed) {
                        LoggerFactory.getLogger("Differangle").warn("[studio] failed to capture video", failure)
                        problem = when {
                            failure is FrameTooLarge -> "画面超过传输上限，请降低画质"
                            failure is LinkageError -> "请检查 WaterMedia 和 Binaries 版本"
                            source is Source.Video -> "WaterMedia 无法解码视频，请检查文件和编解码器"
                            else -> "Windows 画面采集失败，请重新选择窗口或显示器"
                        }
                    }
                } finally {
                    videoDone = true
                }
            }
        }
    }

    private fun readGraphics(encoder: StudioFrames, process: Process) {
        val pixels = ByteArray(quality.width * quality.height * 4)
        process.inputStream.use { input ->
            while (!closed) {
                if (input.readNBytes(pixels, 0, pixels.size) != pixels.size) {
                    if (closed) return
                    if (process.waitFor() == 4) {
                        problem = "Windows 拒绝录屏，请检查“隐私和安全性”中的截图和录屏权限"
                        return
                    }
                    error("Windows capture stream ended")
                }
                val jpeg = encoder.jpeg(ByteBuffer.wrap(pixels), quality.width, quality.height, quality.width * 4)
                if (jpeg != null) frames.offerLatest(StudioFrame(jpeg))
            }
        }
    }

    fun microphone(enabled: Boolean, device: Mixer.Info?) {
        val old = line
        line = null
        old?.close()
        voice.clear()
        bufferingVoice = true
        microphoneGain = MicrophoneGain()
        if (!enabled) return
        val format = AudioFormat(48000f, 16, 1, true, false)
        val input = if (device == null) AudioSystem.getTargetDataLine(format) else AudioSystem.getTargetDataLine(format, device)
        try {
            input.open(format)
            input.start()
        } catch (failure: Exception) {
            input.close()
            throw failure
        }
        line = input
        Thread.ofPlatform().daemon().name("Differangle microphone").start {
            try {
                while (line === input) {
                    val chunk = ByteArray(LivePacket.STEREO / 2)
                    if (input.read(chunk, 0, chunk.size) != chunk.size) break
                    if (line === input) voice.offerLatest(chunk)
                }
            } finally {
                if (line === input) problem = "麦克风连接已中断"
                input.close()
            }
        }
    }

    fun setSound(enabled: Boolean) {
        loopback?.close()
        loopback = null
        original = false
        if (!enabled) return
        val host = ProcessHandle.current().pid()
        when (source) {
            is Source.Desktop -> loopback = WindowsAudio(host, true)
            is Source.Window -> {
                check(source.pid != host && source.pid != 0L && source.pid == WindowsAudio.windowPid(source.hwnd)) {
                    "Invalid application audio target"
                }
                loopback = WindowsAudio(source.pid, false)
            }
            is Source.Video -> Unit
            null -> return
        }
        original = true
    }

    private fun <T : Any> ArrayBlockingQueue<T>.offerLatest(data: T) {
        if (!offer(data)) {
            poll()
            offer(data)
        }
    }

    fun next(base: LivePacket, originalLevel: Int, micLevel: Int): List<LivePacket> {
        var video: ByteArray? = null
        var second: ByteArray? = null
        var audio: ByteArray? = null
        if (source is Source.Video) {
            if (!paused) frames.poll()?.let {
                video = it.video
                second = it.second
                audio = it.audio
                fileTicks++
            }
        } else {
            while (true) {
                val latest = frames.poll()?.video ?: break
                if (quality.fps > 20 && video != null) {
                    video = second ?: video
                    second = latest
                } else video = latest
            }
            audio = loopback?.poll()
        }
        // 暂停或窗口静止时，后来加入的观众也要收到当前画面。
        if (video != null) {
            lastFrame = second ?: checkNotNull(video)
            heartbeat = 0
        } else if (++heartbeat >= 20) {
            video = lastFrame
            heartbeat = 0
        }
        // 麦克风和游戏刻不共用时钟，先留一包余量，避免采集线程稍晚就插入整包静音。
        val voiceData = if (micOn && (!bufferingVoice || voice.size >= 2)) voice.poll() else null
        bufferingVoice = voiceData == null
        val first = LivePacket(base.pos, base.screen, base.session, false, video ?: byteArrayOf(),
            scalePcm(audio, if (original) originalLevel else 0), microphoneGain.process(voiceData, micLevel))
        val extra = second ?: return listOf(first)
        return listOf(first, LivePacket(base.pos, base.screen, base.session, false, extra))
    }

    override fun close() {
        closed = true
        loopback?.close()
        graphics?.destroyForcibly()
        worker?.interrupt()
        microphone(false, null)
    }

    companion object {
        fun scalePcm(data: ByteArray?, volume: Int): ByteArray {
            if (data == null || volume == 0) return byteArrayOf()
            if (volume == 100) return data
            val samples = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            for (i in 0 until samples.limit()) {
                samples.put(i, (samples[i] * volume / 100).coerceIn(-32768, 32767).toShort())
            }
            return data
        }
    }
}
