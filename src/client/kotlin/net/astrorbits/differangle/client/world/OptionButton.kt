package net.astrorbits.differangle.client.world

import net.minecraft.client.gui.components.Button
import net.minecraft.client.input.MouseButtonEvent
import net.minecraft.client.input.MouseButtonInfo
import net.minecraft.network.chat.Component
import org.lwjgl.glfw.GLFW

class OptionButton(
    x: Int, y: Int, width: Int, label: () -> Component, change: (Int) -> Unit,
) : Button.Plain(x, y, width, 20, label(), {
    change(1)
    it.message = label()
}, DEFAULT_NARRATION) {
    private val previous = {
        change(-1)
        message = label()
    }

    override fun isValidClickButton(info: MouseButtonInfo) =
        super.isValidClickButton(info) || info.button() == GLFW.GLFW_MOUSE_BUTTON_RIGHT

    override fun onClick(event: MouseButtonEvent, doubleClick: Boolean) {
        if (event.button() == GLFW.GLFW_MOUSE_BUTTON_RIGHT) previous() else super.onClick(event, doubleClick)
    }
}

inline fun <reified T : Enum<T>> T.cycle(step: Int): T {
    val choices = kotlin.enums.enumEntries<T>()
    return choices[(ordinal + step).mod(choices.size)]
}
