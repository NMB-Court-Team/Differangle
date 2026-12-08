package net.astrorbits.differangle.media

import net.minecraft.util.StringRepresentable

enum class SpeakerChannel(val id: String) : StringRepresentable {
    LEFT("left"),
    RIGHT("right"),
    ALL("all");

    override fun getSerializedName() = id

    companion object {
        val CODEC = StringRepresentable.fromEnum { entries.toTypedArray() }

        fun legacy(index: Int, count: Int) = if (count == 2) entries[index] else ALL
    }
}

data class AudioEmitter(
    val x: Double,
    val y: Double,
    val z: Double,
    val available: Boolean = true,
    // A missing channel keeps the positional routing used by existing PCM callers.
    val channel: SpeakerChannel? = null,
)
