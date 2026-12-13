package net.astrorbits.differangle.test

import net.astrorbits.differangle.client.media.LiveClient
import net.astrorbits.differangle.client.media.SpeakerVoice
import net.astrorbits.differangle.client.media.SpatialAudioOutput
import net.astrorbits.differangle.client.world.ScreenEditor
import net.astrorbits.differangle.media.LivePacket
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import org.lwjgl.glfw.GLFWNativeWin32
import java.util.UUID
import net.astrorbits.differangle.studio.Capture
import net.astrorbits.differangle.studio.Source
import net.astrorbits.differangle.studio.Studio
import net.astrorbits.differangle.studio.StudioScreen
import net.astrorbits.differangle.world.ScreenBlockEntity
import net.astrorbits.differangle.world.SpeakerBinding
import net.astrorbits.differangle.world.SpeakerBlockEntity
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext
import net.minecraft.core.BlockPos
import org.lwjgl.openal.AL10.*
import java.io.File

class StudioGameTest : FabricClientGameTest {
    override fun runTest(context: ClientGameTestContext) {
        val file = File("studio-test.mp4").absoluteFile
        check(ProcessBuilder(Capture.findFFmpeg().absolutePath, "-nostdin", "-v", "error", "-y",
            "-f", "lavfi", "-i", "testsrc2=size=640x360:rate=30", "-f", "lavfi", "-i",
            "sine=frequency=400:sample_rate=48000", "-t", "10", "-c:v", "mpeg4", "-c:a", "aac",
            file.path).inheritIO().start().waitFor() == 0)
        val pos = BlockPos(0, -59, 3)
        val outputs = SpeakerVoice::class.java.getDeclaredField("outputs").apply { isAccessible = true }
        fun output() = (outputs.get(SpeakerVoice) as Map<*, *>).values.singleOrNull() as? SpatialAudioOutput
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
            context.clickScreenButton("直播控制台")
            context.waitForScreen(StudioScreen::class.java)
            context.runOnClient<RuntimeException> {
                (it.gui.screen() as StudioScreen).source = Source.Video(file)
            }
            context.waitTicks(3)
            context.takeScreenshot("studio-controls")
            context.clickScreenButton("开始直播")
            context.runOnClient<RuntimeException> { it.gui.setScreen(null) }
            context.waitFor({ LiveClient.hasVideo(id) && output()?.engine?.source()?.let {
                alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING
            } == true }, 160)
            context.runOnClient<RuntimeException> {
                val xyz = FloatArray(3)
                alGetSourcefv(output()!!.engine.source(), AL_POSITION, xyz)
                check(xyz.toList() == listOf(-1.5f, -58.5f, 3.5f))
            }
            context.waitTicks(12)
            context.takeScreenshot("studio-live")
            context.runOnClient<RuntimeException> { Studio.stop() }
            context.waitFor({ !LiveClient.hasVideo(id) && output() == null }, 60)
            println("STUDIO PASS: local video, server relay, texture, bound speaker and shutdown")
            val voice = LivePacket(pos, UUID.fromString(id), UUID.randomUUID(), false,
                mic = ByteArray(LivePacket.STEREO / 2) { if (it % 2 == 0) 0 else (it / 100 % 2 * 8 - 4).toByte() })
            context.runOnClient<RuntimeException> { repeat(2) { ClientPlayNetworking.send(voice) } }
            context.waitFor({ output()?.engine?.source()?.let { alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING } == true }, 60)
            context.runOnClient<RuntimeException> { ClientPlayNetworking.send(voice.stop()) }
            context.waitFor({ output() == null }, 60)
            println("STUDIO PASS: synthetic microphone, speaker playback and release")
            context.runOnClient<RuntimeException> {
                val window = Source.Window(GLFWNativeWin32.glfwGetWin32Window(it.window.handle()), "Minecraft")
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
