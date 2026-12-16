package net.astrorbits.differangle.test

import net.astrorbits.differangle.client.media.LiveClient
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

    override fun runTest(context: ClientGameTestContext) {
        val file = File("studio-test.mp4").absoluteFile
        check(ProcessBuilder(Capture.findFFmpeg().absolutePath, "-nostdin", "-v", "error", "-y",
            "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-f", "lavfi", "-i",
            "sine=frequency=400:sample_rate=48000", "-t", "10", "-c:v", "mpeg4", "-c:a", "aac",
            file.path).inheritIO().start().waitFor() == 0)
        val pos = BlockPos(0, -59, 3)
        val samples = byteArrayOf(0, 64, 0, -64)
        check(Capture.scalePcm(samples, 200).contentEquals(byteArrayOf(-1, 127, 0, -128)))
        check(Capture.scalePcm(samples, 0).isEmpty())
        context.worldBuilder().create().use { world ->
            world.server.runCommand("fill -3 -61 -1 3 -61 5 stone")
            world.server.runCommand("tp @a 0.5 -60 0 0 2")
            world.server.runCommand("setblock 0 -59 3 differangle:screen_base[facing=north]")
            world.server.runCommand("setblock -2 -59 3 differangle:speaker")
            world.server.runOnServer<RuntimeException> { server ->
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
            val voice = LivePacket(pos, UUID.fromString(id), UUID.randomUUID(), false, mic = verifyMicGain())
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
            context.waitFor({ LiveClient.hasVideo(id) }, 180)
            context.waitTicks(10)
            context.takeScreenshot("studio-window")
            context.runOnClient<RuntimeException> { Studio.stop() }
            context.waitFor({ !LiveClient.hasVideo(id) }, 60)
            println("STUDIO PASS: Windows Graphics Capture")
        }
    }
}
