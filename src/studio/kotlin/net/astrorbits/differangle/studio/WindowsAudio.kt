package net.astrorbits.differangle.studio

import com.sun.jna.Pointer
import com.sun.jna.platform.win32.User32
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.ptr.IntByReference
import net.astrorbits.differangle.media.LivePacket
import net.fabricmc.loader.api.FabricLoader
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.HexFormat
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
        private const val RESOURCE = "/native/windows-x64/studio-capture.exe"
        private val logger = LoggerFactory.getLogger("Differangle")
        val available = WindowsAudio::class.java.getResource(RESOURCE) != null
        internal val executable by lazy {
            val bytes = checkNotNull(WindowsAudio::class.java.getResourceAsStream(RESOURCE)) {
                "Missing Windows capture helper"
            }.use { it.readBytes() }
            // 同一版本的采集程序使用固定路径，供 Windows 识别应用权限。
            val digest = HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes))
            val directory = FabricLoader.getInstance().gameDir.resolve(".fabric/differangle/$digest")
            Files.createDirectories(directory)
            val file = directory.resolve("studio-capture.exe")
            if (!Files.isRegularFile(file) || Files.size(file) != bytes.size.toLong() || !Files.readAllBytes(file).contentEquals(bytes)) {
                val temp = Files.createTempFile(directory, "capture-", ".tmp")
                try {
                    Files.write(temp, bytes)
                    Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING)
                } finally {
                    Files.deleteIfExists(temp)
                }
            }
            file.toAbsolutePath().toString()
        }

        fun windowPid(handle: Long): Long {
            val pid = IntByReference()
            User32.INSTANCE.GetWindowThreadProcessId(WinDef.HWND(Pointer(handle)), pid)
            return pid.value.toLong() and 0xffffffffL
        }
    }
}
