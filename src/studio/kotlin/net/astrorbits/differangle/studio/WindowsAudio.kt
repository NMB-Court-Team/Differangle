package net.astrorbits.differangle.studio

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import net.astrorbits.differangle.media.LivePacket
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.util.concurrent.ArrayBlockingQueue

/** 每次启用声音都创建独立的采集进程和队列，关闭时丢弃尚未发送的样本。 */
class WindowsAudio(target: Long, desktop: Boolean) : AutoCloseable {
    private val queue = ArrayBlockingQueue<ByteArray>(3)
    private val process = ProcessBuilder(executable, ProcessHandle.current().pid().toString(),
        target.toString(), if (desktop) "desktop" else "app")
        .redirectError(ProcessBuilder.Redirect.INHERIT).start()
    @Volatile var failed = false
        private set
    @Volatile private var closed = false

    init {
        Thread.ofVirtual().name("Differangle WASAPI").start {
            try {
                process.inputStream.use { stream ->
                    check(stream.readNBytes(4).contentEquals("PCM1".toByteArray())) { "WASAPI initialization failed" }
                    while (!closed) {
                        val samples = stream.readNBytes(LivePacket.STEREO)
                        if (samples.size != LivePacket.STEREO) break
                        if (!queue.offer(samples)) {
                            queue.poll()
                            queue.offer(samples)
                        }
                    }
                }
            } catch (failure: Exception) {
                if (!closed) logger.warn("[studio] failed to capture application audio", failure)
            } finally {
                failed = !closed
                process.destroyForcibly()
            }
        }
    }

    fun poll(): ByteArray? = queue.poll()

    override fun close() {
        closed = true
        process.destroyForcibly()
        queue.clear()
    }

    companion object {
        private const val RESOURCE = "/native/windows-x64/studio-audio.exe"
        private val logger = LoggerFactory.getLogger("Differangle")
        val available = WindowsAudio::class.java.getResource(RESOURCE) != null
        private val executable by lazy {
            val directory = Files.createTempDirectory("differangle-audio-").toFile()
            directory.deleteOnExit()
            val file = directory.resolve("studio-audio.exe")
            checkNotNull(WindowsAudio::class.java.getResourceAsStream(RESOURCE)) { "Missing WASAPI helper" }.use {
                Files.copy(it, file.toPath())
            }
            file.deleteOnExit()
            file.absolutePath
        }

        fun windowPid(handle: Long): Long {
            val pid = IntByReference()
            User32.INSTANCE.GetWindowThreadProcessId(WinDef.HWND(Pointer(handle)), pid)
            return pid.value.toLong() and 0xffffffffL
        }
    }
}
