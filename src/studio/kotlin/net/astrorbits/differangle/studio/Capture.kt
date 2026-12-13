package net.astrorbits.differangle.studio

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinUser
import net.astrorbits.differangle.media.LivePacket
import net.fabricmc.loader.api.FabricLoader
import java.io.File
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicReference
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

sealed interface Source {
    data class Video(val file: File) : Source
    data class Window(val hwnd: Long, val title: String) : Source
    data object Desktop : Source
}

class Capture(val source: Source?, original: Boolean) : AutoCloseable {
    val frames = AtomicReference<ByteArray>()
    private val sound = ArrayBlockingQueue<ByteArray>(4)
    private val voice = ArrayBlockingQueue<ByteArray>(3)
    private val processes = mutableListOf<Process>()
    @Volatile private var line: TargetDataLine? = null
    @Volatile var ended = false
        private set
    @Volatile var problem: String? = null
        private set
    @Volatile private var closed = false
    val micOn get() = line != null

    init {
        if (source != null) {
            val ffmpeg = findFFmpeg()
            val scale = "scale=${LivePacket.WIDTH}:${LivePacket.HEIGHT}:force_original_aspect_ratio=decrease," +
                "pad=${LivePacket.WIDTH}:${LivePacket.HEIGHT}:(ow-iw)/2:(oh-ih)/2"
            val input = when (source) {
                is Source.Video -> listOf("-re", "-protocol_whitelist", "file,pipe", "-format_whitelist",
                    "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpegts,mpeg,flv", "-i", source.file.absolutePath)
                else -> {
                    val target = if (source is Source.Window) "hwnd=${source.hwnd}" else {
                        val monitor = User32.INSTANCE.MonitorFromWindow(null, WinUser.MONITOR_DEFAULTTOPRIMARY)
                        "hmonitor=${Pointer.nativeValue(monitor.pointer)}"
                    }
                    listOf("-filter_complex", "gfxcapture=$target:display_border=1:max_framerate=12:resize_mode=scale_aspect," +
                        "hwdownload,format=bgra,$scale[screen]", "-map", "[screen]")
                }
            }
            val video = if (source is Source.Video) input + listOf("-vf", "fps=12,$scale") else input
            try {
                val process = launch(ffmpeg, video + listOf("-an", "-c:v", "mjpeg", "-q:v", "12",
                    "-pix_fmt", "yuvj420p", "-flush_packets", "1", "-f", "mpjpeg", "pipe:1"))
                if (original && source is Source.Video) {
                    val audio = launch(ffmpeg, input + listOf("-vn", "-ac", "2", "-ar", "48000", "-f", "s16le", "pipe:1"))
                    Thread.ofVirtual().start {
                        runCatching {
                            audio.inputStream.use { stream ->
                                while (!closed) {
                                    val data = stream.readNBytes(LivePacket.STEREO)
                                    if (data.isEmpty()) break
                                    sound.offerLatest(if (data.size == LivePacket.STEREO) data else data.copyOf(LivePacket.STEREO))
                                }
                            }
                        }
                    }
                }
                Thread.ofVirtual().start {
                    try {
                        process.inputStream.buffered().use { readFrames(it) }
                        if (!closed && process.waitFor() != 0) problem = "无法采集画面，请检查来源和 FFmpeg 版本"
                    } catch (_: Exception) {
                        if (!closed) problem = "读取画面失败"
                    } finally {
                        ended = true
                    }
                }
            } catch (failure: Exception) {
                close()
                throw failure
            }
        }
    }

    private fun launch(ffmpeg: File, args: List<String>): Process =
        ProcessBuilder(listOf(ffmpeg.absolutePath, "-nostdin", "-v", "error") + args)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start().also { processes.add(it) }

    private fun readFrames(input: InputStream) {
        var dropped = 0
        while (!closed) {
            val header = StringBuilder()
            while (!header.endsWith("\r\n\r\n")) {
                val b = input.read()
                if (b == -1) return
                check(header.length < 512) { "Invalid MJPEG header" }
                header.append(b.toChar())
            }
            val size = header.toString().substringAfter("Content-length: ").substringBefore("\r").toInt()
            check(size in 1..1048576) { "Invalid frame size" }
            val data = input.readNBytes(size)
            if (data.size != size) return
            if (size <= LivePacket.MAX_FRAME) {
                dropped = 0
                frames.set(data)
            } else if (++dropped >= 12) {
                problem = "画面数据超过原型传输上限，请更换来源"
                return
            }
        }
    }

    fun microphone(enabled: Boolean, device: Mixer.Info?) {
        val old = line
        line = null
        old?.close()
        voice.clear()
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

    private fun ArrayBlockingQueue<ByteArray>.offerLatest(data: ByteArray) {
        if (!offer(data)) {
            poll()
            offer(data)
        }
    }

    fun next(base: LivePacket) = LivePacket(base.pos, base.screen, base.session, false,
        frames.getAndSet(null) ?: byteArrayOf(), sound.poll() ?: byteArrayOf(),
        if (micOn) voice.poll() ?: byteArrayOf() else byteArrayOf())

    override fun close() {
        closed = true
        processes.forEach { it.destroyForcibly() }
        microphone(false, null)
    }

    companion object {
        fun findFFmpeg(): File {
            val local = FabricLoader.getInstance().configDir.resolve("differangle/studio/ffmpeg.exe").toFile()
            if (local.isFile) return local
            return System.getenv("PATH").split(File.pathSeparator).map { File(it.trim('"'), "ffmpeg.exe") }
                .firstOrNull { it.isAbsolute && it.isFile } ?: error("Missing FFmpeg executable")
        }
    }
}
