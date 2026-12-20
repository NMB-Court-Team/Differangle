package net.astrorbits.differangle.test

import net.astrorbits.differangle.client.media.LiveClient
import net.astrorbits.differangle.DifferangleEvents
import net.astrorbits.differangle.media.LiveRelay
import net.astrorbits.differangle.media.LiveQuality
import net.astrorbits.differangle.client.world.ScreenEditor
import net.astrorbits.differangle.media.LivePacket
import net.astrorbits.differangle.media.SpeakerChannel
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import org.lwjgl.glfw.GLFWNativeWin32
import java.util.UUID
import net.astrorbits.differangle.studio.Capture
import net.astrorbits.differangle.studio.MicrophoneGain
import net.astrorbits.differangle.studio.Source
import net.astrorbits.differangle.studio.Studio
import net.astrorbits.differangle.studio.StudioScreen
import net.astrorbits.differangle.studio.WindowsAudio
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.astrorbits.differangle.world.SpeakerBinding
import net.astrorbits.differangle.world.SpeakerBlockEntity
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext
import net.minecraft.core.BlockPos
import net.minecraft.client.gui.components.Button
import net.minecraft.client.gui.components.EditBox
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.input.MouseButtonInfo
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW
import org.lwjgl.openal.AL10.*
import org.watermedia.api.codecs.*
import org.watermedia.api.util.PixelFormat
import org.watermedia.api.util.SampleType
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.*

class StudioGameTest : FabricClientGameTest {
    private fun tone(hz: Int, amplitude: Int, channels: Int = 1): ByteArray {
        val pcm = ByteBuffer.allocate(LivePacket.STEREO / 2 * channels).order(ByteOrder.LITTLE_ENDIAN)
        repeat(LivePacket.STEREO / 4) { frame ->
            val sample = (sin(2 * PI * hz * frame / 48000) * amplitude).roundToInt().toShort()
            repeat(channels) { pcm.putShort(sample) }
        }
        return pcm.array()
    }

    private fun verifyMicGain(): ByteArray {
        val gain = MicrophoneGain()
        val quiet = tone(600, 1024)
        check(gain.process(quiet.copyOf(), 0).isEmpty())
        val floor = tone(600, 100)
        check(gain.process(floor.copyOf(), 100).contentEquals(floor))
        repeat(20) { gain.process(quiet.copyOf(), 100) }
        val voice = gain.process(quiet.copyOf(), 100)
        check(gain.levelDb == -18)
        check(ByteBuffer.wrap(voice).order(ByteOrder.LITTLE_ENDIAN).getShort(40).toInt() in 5780..5800)
        gain.process(quiet.copyOf(), 50)
        check(gain.levelDb == -24)
        val loud = gain.process(tone(600, 32767), MicrophoneGain.MAX_PERCENT)
        val pcm = ByteBuffer.wrap(loud).order(ByteOrder.LITTLE_ENDIAN)
        check(pcm.getShort(40) in 30000..32766 && pcm.getShort(120) in -32766..-30000)
        println("[studio] verified microphone gain from -33 to -18 dBFS, manual volume, mute and peak limiting")
        return voice
    }

    // 分别测量测试进程回放的原声和话筒测试音，排除其它频率的游戏声音。
    private fun amplitude(data: ByteArray, hz: Int): Double {
        val pcm = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        var real = 0.0
        var imaginary = 0.0
        repeat(data.size / 4) { frame ->
            val sample = pcm.short + pcm.short
            val angle = 2 * PI * hz * frame / 48000
            real += sample * cos(angle)
            imaginary += sample * sin(angle)
        }
        return hypot(real, imaginary) * 4 / data.size
    }

    private fun checkMix(context: ClientGameTestContext, voice: LivePacket) {
        val mixed = LivePacket(voice.pos, voice.screen, voice.session, false, sound = tone(400, 5793, 2), mic = voice.mic)
        WindowsAudio(ProcessHandle.current().pid(), false).use { audio ->
            val ratios = mutableListOf<Double>()
            context.waitFor({
                check(!audio.failed) { "Application loopback failed" }
                ClientPlayNetworking.send(mixed)
                audio.poll()?.let { frame ->
                    val original = amplitude(frame, 400)
                    if (original > 100) ratios += amplitude(frame, 600) / original
                }
                ratios.size >= 7
            }, 120)
            val ratio = ratios.sorted()[ratios.size / 2]
            check(ratio in 0.8..1.2) { "Unexpected microphone to original amplitude ratio: $ratio" }
            println("[studio] measured microphone to original amplitude ratio $ratio")
        }
    }

    private fun atSpeaker(id: String, x: Float, gain: Float): Boolean {
        val source = LiveClient.audioSource(id) ?: return false
        val xyz = FloatArray(3)
        alGetSourcefv(source, AL_POSITION, xyz)
        return xyz.contentEquals(floatArrayOf(x, -58.5f, 3.5f)) && alGetSourcef(source, AL_GAIN) == gain &&
            alGetSourcef(source, AL_MAX_DISTANCE) == 48f && alGetSourcei(source, AL_SOURCE_RELATIVE) == AL_FALSE
    }

    private fun source(key: String) = ScreenEditor.mediaLabel("source",
        Component.translatable("differangle.screen.editor.source.$key"))

    private fun rightClick(context: ClientGameTestContext, label: String) {
        context.runOnClient<RuntimeException> { client ->
            val screen = client.gui.screen()!!
            val button = screen.children().filterIsInstance<Button>().single { it.message.string == label }
            val event = MouseButtonEvent(button.x + 2.0, button.y + 2.0, MouseButtonInfo(GLFW.GLFW_MOUSE_BUTTON_RIGHT, 0))
            check(screen.mouseClicked(event, false))
            screen.mouseReleased(event)
        }
    }

    private fun measurePlayback(context: ClientGameTestContext, id: String, quality: LiveQuality) {
        context.waitTicks(10)
        fun sample() = context.computeOnClient<Triple<Int, Int, Long>, RuntimeException> {
            val texture = checkNotNull(LiveClient.texture(id))
            check(texture.getWidth(0) == quality.width && texture.getHeight(0) == quality.height)
            val (received, presented) = checkNotNull(LiveClient.videoCounts(id))
            Triple(received, presented, System.nanoTime())
        }
        val start = sample()
        context.waitTicks(60)
        val end = sample()
        val seconds = (end.third - start.third) / 1e9
        val received = end.first - start.first
        val presented = end.second - start.second
        println("[studio] measured ${quality.height}p over $seconds seconds: received=$received presented=$presented")
        check(received > 60 && presented > 60) { "Insufficient video frames for high frame rate playback" }
    }

    private fun fullHdVideo(): File {
        val file = File("studio-test-1080p.mp4").absoluteFile
        val video = Encoder.Video(VideoCodec.H264, 1920, 1080, PixelFormat.BGRA, 30)
        CodecsAPI.encoder(Container.MP4, file.toPath(), video, null).use { encoder ->
            val pixels = ByteBuffer.allocateDirect(1920 * 1080 * 4).order(ByteOrder.LITTLE_ENDIAN)
            val colors = pixels.asIntBuffer()
            repeat(1080) { y ->
                repeat(1920) { x ->
                    val grid = if (x % 64 < 2 || y % 64 < 2) 0xffdfebfc.toInt() else
                        0xff000080.toInt() or ((x / 8) shl 16) or ((y / 5) shl 8)
                    colors.put(grid)
                }
            }
            repeat(150) { frame ->
                repeat(1080) { y ->
                    repeat(12) { x -> colors.put(y * 1920 + frame * 12 + x, 0xff087dc0.toInt()) }
                }
                encoder.video(pixels.rewind(), frame * 1000000L / 30)
            }
        }
        return file
    }

    private fun checkMp4(withAudio: Boolean) {
        val file = File("studio-test-${if (withAudio) "aac" else "silent"}.mp4").absoluteFile
        val video = Encoder.Video(VideoCodec.H264, 320, 240, PixelFormat.BGRA, 20)
        val track = if (withAudio) Encoder.Audio(AudioCodec.AAC, 44100, 1, SampleType.S16) else null
        CodecsAPI.encoder(Container.MP4, file.toPath(), video, track).use { encoder ->
            val pixels = ByteBuffer.allocateDirect(320 * 240 * 4)
            val pcm = ByteBuffer.allocateDirect(4410).order(ByteOrder.LITTLE_ENDIAN)
            repeat(2205) { pcm.putShort((4096 * sin(2 * PI * 400 * it / 44100)).roundToInt().toShort()) }
            repeat(20) { tick ->
                encoder.video(pixels.rewind(), tick * 50000L)
                if (withAudio) encoder.audio(pcm.rewind())
            }
        }
        val base = LivePacket(BlockPos.ZERO, UUID.randomUUID(), UUID.randomUUID(), false)
        Capture(Source.Video(file), LiveQuality.STANDARD, true).use { capture ->
            var frames = 0
            var sounds = 0
            val deadline = System.nanoTime() + 12_000_000_000L
            while (!capture.ended) {
                check(capture.problem == null && System.nanoTime() < deadline) { "MP4 decoding failed" }
                val previous = capture.fileTicks
                val packet = capture.next(base, 100, 100).single()
                if (capture.fileTicks == previous) {
                    Thread.sleep(2)
                    continue
                }
                if (packet.video.isNotEmpty()) frames++
                if (packet.sound.any { it != 0.toByte() }) sounds++
            }
            check(capture.hasAudioTrack == withAudio) { "Incorrect MP4 audio track status" }
            check(frames == 20 && (if (withAudio) sounds in 19..22 else sounds == 0)) {
                "Unexpected MP4 output: frames=$frames audio=$sounds"
            }
            println("[studio] decoded MP4 frames=$frames audio=$sounds")
        }
    }

    override fun runTest(context: ClientGameTestContext) {
        checkMp4(true)
        checkMp4(false)
        val fullHd = fullHdVideo()
        val file = File("studio-test.webm").absoluteFile
        val video = Encoder.Video(VideoCodec.VP8, 320, 180, PixelFormat.BGRA, 30)
        val audio = Encoder.Audio(AudioCodec.OPUS, 48000, 2, SampleType.S16)
        CodecsAPI.encoder(Container.WEBM, file.toPath(), video, audio).use { encoder ->
            val pixels = ByteBuffer.allocateDirect(320 * 180 * 4).order(ByteOrder.LITTLE_ENDIAN)
            val pcm = ByteBuffer.allocateDirect(LivePacket.STEREO).put(tone(400, 4096, 2)).flip()
            repeat(200) { tick ->
                for (frame in (tick * 3 + 1) / 2 until ((tick + 1) * 3 + 1) / 2) {
                    repeat(320 * 180) { i -> pixels.putInt(i * 4, if (i % 320 < frame) 0xff0099ff.toInt() else 0xffcc3333.toInt()) }
                    encoder.video(pixels.rewind(), frame * 1000000L / 30)
                }
                encoder.audio(pcm.rewind())
            }
        }
        val pos = BlockPos(0, -59, 3)
        val samples = byteArrayOf(0, 64, 0, -64)
        check(Capture.scalePcm(samples, 200).contentEquals(byteArrayOf(-1, 127, 0, -128)))
        check(Capture.scalePcm(samples, 0).isEmpty())
        context.worldBuilder().create().use { world ->
            world.server.runCommand("fill -3 -61 -1 3 -61 5 stone")
            world.server.runCommand("tp @a 0.5 -60 0 0 2")
            world.server.runCommand("setblock 0 -59 3 differangle:screen_base[facing=north]")
            world.server.runCommand("setblock -2 -59 3 differangle:speaker")
            val captured = java.util.concurrent.atomic.AtomicReference<LivePacket>()
            val recorded = java.util.concurrent.atomic.AtomicInteger()
            world.server.runOnServer<RuntimeException> { server ->
                DifferangleEvents.LIVE_FRAME.register { _, frame ->
                    recorded.incrementAndGet()
                    if (frame.video.isNotEmpty() && frame.sound.isNotEmpty()) captured.compareAndSet(null, frame)
                }
                server.playerList.op(server.playerList.players.single().nameAndId())
                val level = server.overworld()
                val screen = level.getBlockEntity(pos) as ScreenBlockEntity
                val speaker = level.getBlockEntity(BlockPos(-2, -59, 3)) as SpeakerBlockEntity
                screen.bindSpeakers(listOf(SpeakerBinding(speaker.speakerUuid, speaker.blockPos)))
            }
            context.waitFor({ (it.level?.getBlockEntity(pos) as? ScreenBlockEntity)?.speakers?.size == 1 }, 200)
            context.waitTicks(10)
            val id = context.computeOnClient<String, RuntimeException> { client ->
                val entity = client.level!!.getBlockEntity(pos) as ScreenBlockEntity
                client.gui.setScreen(ScreenEditor(entity))
                entity.screenUuid.toString()
            }
            rightClick(context, source("camera").string)
            context.clickScreenButton(source("image").string)
            context.clickScreenButton(Component.translatable("differangle.screen.editor.page.speakers", 1).string)
            context.waitTicks(2)
            context.takeScreenshot("screen-speakers")
            context.runOnClient<RuntimeException> {
                Studio.micEnabled = false
                Studio.videoSound = true
                Studio.selectDevice(null)
                Studio.quality = LiveQuality.STANDARD
            }
            context.clickScreenButton("直播控制台")
            context.waitForScreen(StudioScreen::class.java)
            rightClick(context, "画质　640 × 360　20 FPS")
            context.runOnClient<RuntimeException> { check(Studio.quality == LiveQuality.LOW) }
            context.clickScreenButton("输入设备　系统默认")
            context.clickScreenButton("系统默认")
            context.clickScreenButton("共享桌面")
            context.clickScreenButton("返回")
            context.runOnClient<RuntimeException> {
                Studio.quality = LiveQuality.HIGH
                Studio.originalLevel = 100
                (it.gui.screen() as StudioScreen).source = Source.Video(file)
            }
            context.waitTicks(3)
            context.takeScreenshot("studio-controls")
            context.clickScreenButton("开始直播")
            context.waitFor({ LiveClient.hasVideo(id) && LiveClient.audioSource(id)?.let {
                alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING
            } == true }, 160)
            println("[studio] decoded local video and audio with WaterMedia")
            measurePlayback(context, id, LiveQuality.HIGH)
            context.runOnClient<RuntimeException> {
                val xyz = FloatArray(3)
                alGetSourcefv(LiveClient.audioSource(id)!!, AL_POSITION, xyz)
                check(xyz.toList() == listOf(-1.5f, -58.5f, 3.5f))
                check(LiveClient.texture(id)!!.getWidth(0) == 1280)
            }
            context.clickScreenButton("暂停视频")
            val progress = context.computeOnClient<Long, RuntimeException> { Studio.capture!!.fileTicks }
            context.clickScreenButton("返回")
            context.clickScreenButton(Component.translatable("differangle.screen.editor.page.media").string)
            context.runOnClient<RuntimeException> { client ->
                val editor = client.gui.screen()!!
                check(!editor.children().filterIsInstance<Button>().single { it.message.string == source("local").string }.active)
                editor.children().filterIsInstance<EditBox>().single().value = "48"
            }
            context.waitTicks(2)
            context.takeScreenshot("screen-local")
            context.clickScreenButton(Component.translatable("differangle.screen.editor.apply").string)
            context.waitFor({ LiveClient.audioSource(id)?.let { alGetSourcef(it, AL_MAX_DISTANCE) == 48f } == true }, 80)
            context.runOnClient<RuntimeException> { client ->
                client.gui.setScreen(ScreenEditor(client.level!!.getBlockEntity(pos) as ScreenBlockEntity))
            }
            context.clickScreenButton("直播控制台")
            context.waitTicks(24)
            context.takeScreenshot("studio-paused")
            context.runOnClient<RuntimeException> {
                check(Studio.capture!!.fileTicks == progress && LiveClient.hasVideo(id))
                check(alGetSourcei(LiveClient.audioSource(id)!!, AL_SOURCE_STATE) != AL_PLAYING)
            }
            context.clickScreenButton("继续播放")
            context.waitFor({ Studio.capture!!.fileTicks > progress && alGetSourcei(LiveClient.audioSource(id)!!, AL_SOURCE_STATE) == AL_PLAYING }, 60)
            context.runOnClient<RuntimeException> { it.gui.setScreen(null) }
            println("STUDIO PASS: 720p, pause, resume and PCM volume")
            if (WindowsAudio.available) {
                WindowsAudio(ProcessHandle.current().pid(), false).use { audio ->
                    context.waitFor({
                        check(!audio.failed) { "Application loopback did not start" }
                        audio.poll()?.any { it.toInt() != 0 } == true
                    }, 120)
                }
                println("STUDIO PASS: WASAPI loopback on test game process")
            }
            context.waitTicks(12)
            context.takeScreenshot("studio-live")
            context.runOnClient<RuntimeException> { client ->
                client.gui.setScreen(ScreenEditor(client.level!!.getBlockEntity(pos) as ScreenBlockEntity))
            }
            context.clickScreenButton("直播控制台")
            rightClick(context, "视频原声　开")
            context.clickScreenButton("结束直播")
            context.waitFor({ !LiveClient.hasVideo(id) && LiveClient.audioSource(id) == null }, 60)
            context.clickScreenButton("返回")
            context.runOnClient<RuntimeException> { client ->
                check(client.gui.screen()!!.children().filterIsInstance<Button>().any { it.message == source("camera") && it.active })
            }
            context.clickScreenButton("直播控制台")
            context.runOnClient<RuntimeException> { client ->
                val console = client.gui.screen() as StudioScreen
                check(console.source == Source.Video(file))
                check(console.children().filterIsInstance<Button>().any { it.message.string == "视频原声　关" })
                client.gui.setScreen(null)
            }
            println("STUDIO PASS: reverse options, input list, local source, shared distance and retained settings")
            println("STUDIO PASS: local video, server relay, texture, bound speaker and shutdown")
            context.runOnClient<RuntimeException> {
                Studio.quality = LiveQuality.FULL_HD
                Studio.start(it.level!!.getBlockEntity(pos) as ScreenBlockEntity, Source.Video(fullHd), false, false)
            }
            context.waitFor({ LiveClient.hasVideo(id) }, 120)
            measurePlayback(context, id, LiveQuality.FULL_HD)
            context.takeScreenshot("studio-full-hd")
            context.runOnClient<RuntimeException> { Studio.stop() }
            context.waitFor({ !LiveClient.hasVideo(id) }, 60)
            val voice = LivePacket(pos, UUID.fromString(id), UUID.randomUUID(), false, mic = verifyMicGain())
            val replay = UUID.randomUUID()
            val before = recorded.get()
            world.server.runOnServer<RuntimeException> { server ->
                val frame = checkNotNull(captured.get())
                check(frame.validDelivery())
                repeat(3) {
                    check(LiveRelay.replay(server.overworld(), pos, replay, false, frame.video, frame.sound, voice.mic))
                }
            }
            context.waitFor({ LiveClient.hasVideo(id) && atSpeaker(id, -1.5f, 1f) &&
                alGetSourcei(LiveClient.audioSource(id)!!, AL_SOURCE_STATE) == AL_PLAYING }, 80)
            world.server.runOnServer<RuntimeException> { server ->
                check(LiveRelay.replay(server.overworld(), pos, replay, true, byteArrayOf(), byteArrayOf(), byteArrayOf()))
                check(recorded.get() == before) { "Replay triggered recording callbacks" }
            }
            context.waitFor({ !LiveClient.hasVideo(id) && LiveClient.audioSource(id) == null }, 60)
            println("[studio] verified replay texture, bound speaker, cleanup and recording isolation")
            context.runOnClient<RuntimeException> { repeat(2) { ClientPlayNetworking.send(voice) } }
            context.waitFor({ LiveClient.audioSource(id)?.let { alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING } == true }, 60)
            context.runOnClient<RuntimeException> {
                check(LiveClient.isLive(voice.screen) && !LiveClient.hasVideo(id))
                check(atSpeaker(id, -1.5f, 1f))
            }
            world.server.runCommand("setblock 2 -59 3 differangle:speaker")
            world.server.runOnServer<RuntimeException> { server ->
                val level = server.overworld()
                val screen = level.getBlockEntity(pos) as ScreenBlockEntity
                val speaker = level.getBlockEntity(BlockPos(2, -59, 3)) as SpeakerBlockEntity
                screen.bindSpeakers(listOf(SpeakerBinding(speaker.speakerUuid, speaker.blockPos, SpeakerChannel.RIGHT)))
                screen.configure(screen.config.copy(media = screen.config.media.copy(volume = 0.75f)))
            }
            context.waitFor({
                ClientPlayNetworking.send(voice)
                atSpeaker(id, 2.5f, 0.75f) && alGetSourcei(LiveClient.audioSource(id)!!, AL_SOURCE_STATE) == AL_PLAYING
            }, 60)
            if (WindowsAudio.available) checkMix(context, voice)
            world.server.runCommand("setblock 2 -59 3 air")
            context.waitFor({
                ClientPlayNetworking.send(voice)
                LiveClient.audioSource(id)?.let { alGetSourcef(it, AL_GAIN) == 0f } == true
            }, 60)
            println("[studio] verified microphone at x=-1.5, rebound right channel at x=2.5, range 48, mute after removal")
            context.runOnClient<RuntimeException> { ClientPlayNetworking.send(voice.stop()) }
            context.waitFor({ !LiveClient.isLive(voice.screen) && LiveClient.audioSource(id) == null }, 60)
            println("STUDIO PASS: synthetic microphone, speaker playback and release")
            context.runOnClient<RuntimeException> {
                val window = Source.Window(GLFWNativeWin32.glfwGetWin32Window(it.window.handle()), "Minecraft")
                Studio.quality = LiveQuality.STANDARD
                Studio.start(it.level!!.getBlockEntity(pos) as ScreenBlockEntity, window, false, false)
            }
            context.waitFor({ LiveClient.hasVideo(id) || Studio.capture == null }, 180)
            if (context.computeOnClient<Boolean, RuntimeException> { Studio.capture == null }) {
                check(Studio.message.startsWith("Windows 拒绝录屏")) { "Unexpected Windows capture failure" }
                println("[studio] skipped window frames after Windows denied capture permission")
                return@use
            }
            context.waitTicks(10)
            context.takeScreenshot("studio-window")
            context.runOnClient<RuntimeException> { Studio.stop() }
            context.waitFor({ !LiveClient.hasVideo(id) }, 60)
            println("STUDIO PASS: Windows Graphics Capture")
        }
    }
}
