package net.astrorbits.differangle.test

import net.astrorbits.differangle.client.media.SpatialAudioOutput
import net.astrorbits.differangle.client.world.ScreenEditor
import org.lwjgl.glfw.GLFW.GLFW_MOUSE_BUTTON_1
import org.lwjgl.openal.AL10.*
import org.lwjgl.openal.AL11.AL_SAMPLE_OFFSET
import net.astrorbits.differangle.media.*
import net.astrorbits.differangle.world.*
import net.fabricmc.fabric.api.client.gametest.v1.FabricClientGameTest
import net.fabricmc.fabric.api.client.gametest.v1.context.ClientGameTestContext
import net.fabricmc.fabric.api.event.player.UseItemCallback
import net.minecraft.client.gui.components.AbstractSliderButton
import net.minecraft.client.renderer.item.ItemStackRenderState
import net.minecraft.core.BlockPos
import net.minecraft.core.component.DataComponents
import net.minecraft.nbt.CompoundTag
import net.minecraft.network.chat.Component
import net.minecraft.util.ProblemReporter
import net.minecraft.util.RandomSource
import net.minecraft.world.InteractionHand
import net.minecraft.world.item.ItemDisplayContext
import net.minecraft.world.item.component.TypedEntityData
import net.minecraft.world.level.storage.TagValueInput
import net.minecraft.world.phys.BlockHitResult
import org.watermedia.api.player.ALEngine
import org.watermedia.api.player.SFXEngine
import org.watermedia.api.util.SampleType
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioBindingGameTest : FabricClientGameTest {
    override fun runTest(context: ClientGameTestContext) {
        context.runOnClient<RuntimeException> { verifyNativeAudio() }
        context.worldBuilder().create().use { world ->
            val screenPos = BlockPos(0, -59, 3)
            fun aim(x: Double) {
                world.server.runCommand("tp @a $x -60 0 0 2")
                context.waitTicks(5)
            }
            fun use() {
                context.input.pressKey { it.keyUse }
                context.waitTicks(6)
            }
            fun model(channel: SpeakerChannel) {
                val suffix = if (channel == SpeakerChannel.ALL) "" else "_${channel.id}"
                context.waitFor({ client ->
                    val player = client.player!!
                    val stack = player.mainHandItem
                    val state = ItemStackRenderState()
                    client.itemModelResolver.updateForLiving(state, stack, ItemDisplayContext.FIRST_PERSON_RIGHT_HAND, player)
                    state.pickParticleMaterial(RandomSource.create())?.sprite()?.contents()?.name()?.toString() ==
                        "differangle:item/binding_tool$suffix"
                }, 100)
                context.waitTicks(8)
                context.takeScreenshot("binding-tool-${channel.id}")
            }
            world.server.runCommand("tp @a 0.5 -60 0 0 2")
            world.server.runCommand("fill -2 -61 -1 3 -61 4 stone")
            world.server.runCommand("setblock 0 -59 3 differangle:screen_base")
            world.server.runCommand("setblock -1 -59 3 differangle:speaker")
            world.server.runCommand("setblock 1 -59 3 differangle:speaker")
            world.server.runCommand("setblock 2 -59 3 differangle:speaker")
            world.server.runCommand("item replace entity @a weapon.mainhand with differangle:binding_tool")
            world.server.runOnServer<RuntimeException> { server ->
                server.playerList.op(server.playerList.players.single().nameAndId())
            }
            model(SpeakerChannel.ALL)
            use()
            aim(-0.5)
            context.input.pressKey { it.keyAttack }
            model(SpeakerChannel.LEFT)
            use()
            use()
            aim(1.5)
            context.input.pressKey { it.keyAttack }
            model(SpeakerChannel.RIGHT)
            use()
            aim(2.5)
            context.input.pressKey { it.keyAttack }
            model(SpeakerChannel.ALL)
            use()
            aim(0.5)
            use()
            context.waitFor({ client ->
                (client.level?.getBlockEntity(screenPos) as? ScreenBlockEntity)?.speakers?.map { it.channel } ==
                    SpeakerChannel.entries
            }, 100)

            aim(2.5)
            context.input.pressKey { it.keyAttack }
            context.waitTicks(5)
            use()
            aim(0.5)
            use()
            context.waitFor({ client ->
                (client.level?.getBlockEntity(screenPos) as? ScreenBlockEntity)?.speakers?.map { it.channel } ==
                    listOf(SpeakerChannel.LEFT, SpeakerChannel.RIGHT, SpeakerChannel.LEFT)
            }, 100)
            aim(2.5)
            repeat(2) {
                context.input.pressKey { it.keyAttack }
                context.waitTicks(5)
            }
            use()
            aim(0.5)
            use()

            world.server.runOnServer<RuntimeException> { server ->
                val player = server.playerList.players.single()
                val level = server.overworld()
                val screen = level.getBlockEntity(screenPos) as ScreenBlockEntity
                val bindings = screen.speakers
                check(bindings.map { it.pos.x } == listOf(-1, 1, 2))
                val restored = ScreenBlockEntity(screen.blockPos, screen.blockState)
                check(TypedEntityData.of(WorldResources.screenType, screen.saveWithoutMetadata(level.registryAccess())).loadInto(restored, level.registryAccess()))
                check(restored.speakers == bindings)
                val legacy = CompoundTag()
                bindings.take(2).forEachIndexed { index, binding ->
                    legacy.putString("speaker_${index}_uuid", binding.uuid.toString())
                    legacy.putLong("speaker_${index}_pos", binding.pos.asLong())
                }
                restored.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), legacy))
                check(restored.speakers == bindings.take(2))
                legacy.remove("speaker_1_uuid")
                restored.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), legacy))
                check(restored.speakers == listOf(bindings.first().copy(channel = SpeakerChannel.ALL)))

                val cameraPos = player.eyePosition.add(player.lookAngle.scale(1.0))
                val camera = CameraController.create(level, "binding-test", net.astrorbits.differangle.camera.Position(cameraPos.x, cameraPos.y, cameraPos.z), net.astrorbits.differangle.camera.Rotation())
                UseItemCallback.EVENT.invoker().interact(player, level, InteractionHand.MAIN_HAND)
                val cameraTag = player.mainHandItem.get(DataComponents.CUSTOM_DATA)!!.copyTag()
                check(cameraTag.getStringOr("camera", "") == camera.uuid.toString())
                check(!cameraTag.contains("speakers"))
                camera.setPos(20.0, -59.0, 20.0)
            }
            use()
            context.waitFor({ client ->
                (client.level?.getBlockEntity(screenPos) as? ScreenBlockEntity)?.config?.cameraUuid != null
            }, 100)
            aim(2.5)
            context.input.pressKey { it.keyAttack }
            context.waitTicks(5)
            use()
            context.input.holdKey { it.keyShift }
            context.waitTicks(2)
            use()
            context.input.releaseKey { it.keyShift }
            aim(0.5)
            use()
            world.server.runOnServer<RuntimeException> { server ->
                val stack = server.playerList.players.single().mainHandItem
                check(stack.get(DataComponents.CUSTOM_DATA) == null)
                check(stack.get(DataComponents.CUSTOM_MODEL_DATA)?.getString(0) == "left")
                val screen = server.overworld().getBlockEntity(screenPos) as ScreenBlockEntity
                check(screen.speakers.map { it.channel } == SpeakerChannel.entries)
                println("AUDIO BINDING PASS: mouse controls, three models, three speakers, persistence, legacy data and clear")
            }

            world.server.runCommand("item replace entity @a weapon.mainhand with minecraft:air")
            context.waitTicks(5)
            verifyVolumeSlider(context, screenPos)
            world.server.runOnServer<RuntimeException> { server ->
                val level = server.overworld()
                val screen = level.getBlockEntity(screenPos) as ScreenBlockEntity
                val restored = ScreenBlockEntity(screen.blockPos, screen.blockState)
                val saved = screen.saveWithoutMetadata(level.registryAccess())
                restored.loadCustomOnly(TagValueInput.create(ProblemReporter.DISCARDING, level.registryAccess(), saved))
                check(restored.config.media.volume == 4f)
            }
            println("VOLUME SLIDER PASS: default 100%, drag from 0% to 400%, save and reopen")
        }
    }

    private fun verifyVolumeSlider(context: ClientGameTestContext, screenPos: BlockPos) {
        fun openMediaSettings() {
            context.input.pressKey { it.keyUse }
            context.waitForScreen(ScreenEditor::class.java)
            context.clickScreenButton(Component.translatable("differangle.screen.editor.page.media").string)
        }
        fun checkPercent(percent: Int) {
            context.runOnClient<RuntimeException> { client ->
                val slider = client.gui.screen()!!.children().filterIsInstance<AbstractSliderButton>().minBy { it.width }
                check(slider.message == Component.translatable("options.percent_value", ScreenEditor.label("volume"), percent))
            }
        }
        fun pointAtEnd(maximum: Boolean) {
            val cursor = context.computeOnClient<Pair<Double, Double>, RuntimeException> { client ->
                val editor = client.gui.screen()!!
                val slider = editor.children().filterIsInstance<AbstractSliderButton>().minBy { it.width }
                val x = slider.x + if (maximum) slider.width - 2 else 2
                val y = slider.y + slider.height / 2.0
                x.toDouble() * client.window.screenWidth / editor.width to y * client.window.screenHeight / editor.height
            }
            context.input.setCursorPos(cursor.first, cursor.second)
        }

        openMediaSettings()
        checkPercent(100)
        context.takeScreenshot("volume-slider-default")
        pointAtEnd(maximum = false)
        context.input.holdMouse(GLFW_MOUSE_BUTTON_1)
        context.waitTick()
        checkPercent(0)
        pointAtEnd(maximum = true)
        context.waitTick()
        context.input.releaseMouse(GLFW_MOUSE_BUTTON_1)
        checkPercent(400)
        context.takeScreenshot("volume-slider-maximum")
        context.clickScreenButton(Component.translatable("differangle.screen.editor.apply").string)
        context.waitFor({ client ->
            (client.level?.getBlockEntity(screenPos) as? ScreenBlockEntity)?.config?.media?.volume == 4f
        }, 100)
        openMediaSettings()
        checkPercent(400)
        context.runOnClient<RuntimeException> { it.gui.setScreen(null) }
    }

    private fun verifyNativeAudio() {
        val spatial = SpatialAudioOutput(2)
        val output = spatial.engine
        // WaterMedia exposes these operations to its decoder, while game code uses MediaPlayer.
        fun call(name: String, vararg args: Any): Any? =
            SFXEngine::class.java.declaredMethods.single { it.name == name && it.parameterCount == args.size }
                .apply { isAccessible = true }.invoke(output, *args)
        val left = AudioEmitter(-3.0, 1.0, 2.0, channel = SpeakerChannel.LEFT)
        val right = AudioEmitter(3.0, 1.0, 2.0, channel = SpeakerChannel.RIGHT)
        val all = AudioEmitter(0.0, 1.0, 6.0, channel = SpeakerChannel.ALL)
        val request = MediaRequest(MediaConfig(volume = 0.8f, audibleDistance = 32f), speakers = listOf(right, all, left))
        val pcm = ByteBuffer.allocateDirect(48000 * 4).order(ByteOrder.nativeOrder())
        pcm.putShort(0, 12000)
        pcm.putShort(2, 4000)
        val render = ALEngine::class.java.getDeclaredMethod("render", ByteBuffer::class.java, ALEngine.Mix::class.java)
            .apply { isAccessible = true }
        var sources = intArrayOf()
        fun position(source: Int): List<Float> = FloatArray(3).also { alGetSourcefv(source, AL_POSITION, it) }.toList()
        fun queued() = output.sinks().map { alGetSourcei(it.source(), AL_BUFFERS_QUEUED) }
        try {
            spatial.update(request)
            sources = output.sinks().map { it.source() }.toIntArray()
            check(sources.size == 3 && sources.toSet().size == 3 && sources[0] == output.source())
            check(output.sinks().map { it.mix() } == listOf(ALEngine.Mix.RIGHT, ALEngine.Mix.MONO, ALEngine.Mix.LEFT))
            check(call("format", SampleType.S16, 2, 48000) == true)
            check(output.sinks().map { (render.invoke(output, pcm, it.mix()) as ByteBuffer).getShort(0).toInt() } ==
                listOf(4000, 8000, 12000))
            check(sources.map(::position) == listOf(listOf(3f, 1f, 2f), listOf(0f, 1f, 6f), listOf(-3f, 1f, 2f)))
            sources.forEach {
                check(alGetSourcei(it, AL_SOURCE_RELATIVE) == AL_FALSE)
                check(alGetSourcei(it, 0xD000) == 0xD003)
                check(alGetSourcef(it, AL_MAX_DISTANCE) == 32f)
                check(alGetSourcef(it, AL_REFERENCE_DISTANCE) == 0f)
                check(alGetSourcef(it, AL_GAIN) == 0.8f)
            }
            val movingSpeakers = request.speakers.toMutableList()
            val closer = request.copy(speakers = movingSpeakers, config = request.config.copy(audibleDistance = 16f))
            spatial.update(closer)
            movingSpeakers[0] = right.copy(x = 6.0)
            spatial.update(closer)
            check(position(sources[0]) == listOf(6f, 1f, 2f))
            check(sources.all { alGetSourcef(it, AL_MAX_DISTANCE) == 16f && alGetSourcef(it, AL_GAIN) == 0.8f })

            val amplified = request.copy(config = request.config.copy(volume = 4f))
            spatial.update(amplified)
            check(sources.all { alGetSourcef(it, AL_GAIN) == 4f && alGetSourcef(it, AL_MAX_GAIN) == 4f })
            spatial.update(amplified, categoryGain = 0.5f)
            check(sources.all { alGetSourcef(it, AL_GAIN) == 2f })
            spatial.update(amplified.copy(config = amplified.config.copy(volume = 0f)))
            check(sources.all { alGetSourcef(it, AL_GAIN) == 0f })
            spatial.update(request)
            repeat(2) { check(call("upload", pcm) == true) }
            check(queued() == listOf(2, 2, 2))
            check(call("upload", pcm) == false)
            check(queued() == listOf(2, 2, 2))
            output.buffers().forEach { check(alGetBufferi(it, AL_CHANNELS) == 1) }
            check((call("pendingMs") as Long) in 2000L..2200L)

            spatial.update(request.copy(speakers = listOf(left.copy(x = 8.0))))
            check(position(output.source()) == listOf(8f, 1f, 2f))
            check(output.sinks().single().mix() == ALEngine.Mix.LEFT)
            check(queued() == listOf(2))
            check(sources.drop(1).none { alIsSource(it) })
            spatial.update(request.copy(config = request.config.copy(attenuation = AudioAttenuation.NONE),
                speakers = listOf(left.copy(available = false))))
            check(alGetSourcef(output.source(), AL_GAIN) == 0f)
            spatial.update(request.copy(config = request.config.copy(attenuation = AudioAttenuation.NONE)))
            sources = output.sinks().map { it.source() }.toIntArray()
            check(queued() == listOf(2, 2, 2))
            check(sources.all { alGetSourcei(it, 0xD000) == AL_NONE })
            check(call("speed", 1.25f) == true)
            check(sources.all { alGetSourcef(it, AL_PITCH) == 1.25f })
            call("play")
            check(sources.all { alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING })
            call("pause")
            check(sources.all { alGetSourcei(it, AL_SOURCE_STATE) == AL_PAUSED })
            check(sources.map { alGetSourcei(it, AL_SAMPLE_OFFSET) }.distinct().size == 1)
            call("play")
            call("flush")
            check(queued() == listOf(0, 0, 0))
            check(call("pendingMs") == 0L)
            check(call("upload", pcm) == true)
            check(queued() == listOf(1, 1, 1))
            call("play")
            check(sources.all { alGetSourcei(it, AL_SOURCE_STATE) == AL_PLAYING })
            check(alGetError() == AL_NO_ERROR)
        } finally { output.release() }
        check(sources.none { alIsSource(it) })
        output.release() // Closing and a late game-thread update are safe after decoder teardown.
        spatial.update(request)
        check(alGetError() == AL_NO_ERROR)
        println("NATIVE AUDIO PASS: gain 0 to 4, left/right PCM separation, all-channel mix, live rebinding and release")
    }
}
