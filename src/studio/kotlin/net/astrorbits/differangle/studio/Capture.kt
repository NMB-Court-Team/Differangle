package net.astrorbits.differangle.studio

import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.LiveQuality
import net.fabricmc.loader.api.FabricLoader
import java.io.File
import java.io.InputStream
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.TimeUnit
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
    private val frames = ArrayBlockingQueue<ByteArray>(3)
    private val sound = ArrayBlockingQueue<ByteArray>(4)
    private val voice = ArrayBlockingQueue<ByteArray>(3)
    private var microphoneGain = MicrophoneGain()
    val micLevelDb get() = microphoneGain.levelDb
    private val processes = mutableListOf<Process>()
    @Volatile private var line: TargetDataLine? = null
    @Volatile private var videoDone = false
    @Volatile private var soundDone = source !is Source.Video
    private var lastFrame = byteArrayOf()
    private var heartbeat = 0
    var paused = false
    var fileTicks = 0L
        private set
    val ended get() = videoDone && frames.isEmpty() && soundDone && sound.isEmpty()
    @Volatile var problem: String? = null
        private set
    @Volatile private var closed = false
    val micOn get() = line != null

    init {
        if (source != null) {
            val ffmpeg = findFFmpeg()
            val scale = "scale=${quality.width}:${quality.height}:force_original_aspect_ratio=decrease," +
                "pad=${quality.width}:${quality.height}:(ow-iw)/2:(oh-ih)/2"
            val input = when (source) {
                is Source.Video -> listOf("-protocol_whitelist", "file,pipe", "-format_whitelist",
                    "mov,mp4,m4a,3gp,3g2,mj2,matroska,webm,avi,mpegts,mpeg,flv", "-i", source.file.absolutePath)
                else -> {
                    val target = if (source is Source.Window) "hwnd=${source.hwnd}" else "hmonitor=${(source as Source.Desktop).handle}"
                    listOf("-filter_complex", "gfxcapture=$target:display_border=1:max_framerate=${quality.fps}:resize_mode=scale_aspect," +
                        "hwdownload,format=bgra,$scale[screen]", "-map", "[screen]")
                }
            }
            val video = if (source is Source.Video) input + listOf("-vf", "fps=${quality.fps}:start_time=0,$scale")
                else input + listOf("-fps_mode", "passthrough")
            try {
                val process = launch(ffmpeg, video + listOf("-an", "-c:v", "mjpeg", "-q:v", "12",
                    "-pix_fmt", "yuvj420p", "-flush_packets", "1", "-f", "mpjpeg", "pipe:1"))
                if (source is Source.Video) {
                    val audio = launch(ffmpeg, input + listOf("-vn", "-af", "aresample=async=1:first_pts=0",
                        "-ac", "2", "-ar", "48000", "-f", "s16le", "pipe:1"))
                    Thread.ofVirtual().start {
                        try {
                            audio.inputStream.use { stream ->
                                while (!closed) {
                                    val data = stream.readNBytes(LivePacket.STEREO)
                                    if (data.isEmpty()) break
                                    sound.enqueue(if (data.size == LivePacket.STEREO) data else data.copyOf(LivePacket.STEREO))
                                }
                            }
                        } catch (_: java.io.IOException) {
                            if (!closed) problem = "读取视频原声失败"
                        } finally {
                            soundDone = true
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
                        videoDone = true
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
            if (size <= LivePacket.MAX_FRAME * LivePacket.MAX_PARTS) {
                dropped = 0
                if (source is Source.Video) frames.enqueue(data) else frames.offerLatest(data)
            } else if (++dropped >= 12) {
                problem = "画面超过传输上限，请降低画质"
                return
            } else if (source is Source.Video) {
                frames.enqueue(byteArrayOf())
            }
        }
    }

    fun microphone(enabled: Boolean, device: Mixer.Info?) {
        val old = line
        line = null
        old?.close()
        voice.clear()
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

    private fun ArrayBlockingQueue<ByteArray>.offerLatest(data: ByteArray) {
        if (!offer(data)) {
            poll()
            offer(data)
        }
    }

    private fun ArrayBlockingQueue<ByteArray>.enqueue(data: ByteArray) {
        while (!closed && !offer(data, 100, TimeUnit.MILLISECONDS)) { }
    }

    // 文件解码受队列容量限制。只有画面和原声都准备好后才推进文件时钟，暂停期间仍发送麦克风。
    fun next(base: LivePacket, originalLevel: Int, micLevel: Int): LivePacket {
        var video: ByteArray? = null
        var audio: ByteArray? = null
        if (source is Source.Video) {
            val needsFrame = fileTicks % (20 / quality.fps) == 0L
            if (!paused && (!needsFrame || frames.isNotEmpty() || videoDone) && (sound.isNotEmpty() || soundDone)) {
                if (needsFrame) video = frames.poll()
                audio = sound.poll()
                fileTicks++
            }
        } else {
            while (frames.isNotEmpty()) video = frames.poll()
            audio = loopback?.poll()
        }
        // 暂停或窗口静止时，后来加入的观众也要收到当前画面。
        if (video != null && video.isNotEmpty()) {
            lastFrame = video
            heartbeat = 0
        } else if (++heartbeat >= 20) {
            video = lastFrame
            heartbeat = 0
        }
        val voiceData = if (micOn) voice.poll() else null
        return LivePacket(base.pos, base.screen, base.session, false, video ?: byteArrayOf(),
            scalePcm(audio, if (original) originalLevel else 0), microphoneGain.process(voiceData, micLevel))
    }

    override fun close() {
        closed = true
        loopback?.close()
        processes.forEach { it.destroyForcibly() }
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

        fun findFFmpeg(): File {
            val local = FabricLoader.getInstance().configDir.resolve("differangle/studio/ffmpeg.exe").toFile()
            if (local.isFile) return local
            return System.getenv("PATH").split(File.pathSeparator).map { File(it.trim('"'), "ffmpeg.exe") }
                .firstOrNull { it.isAbsolute && it.isFile } ?: error("Missing FFmpeg executable")
        }
    }
}
