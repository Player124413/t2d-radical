package io.xob0t.t2d.input

/** A whole editable touch layout: an ordered list of controls (later controls draw on top). */
data class TouchLayout(
    var name: String = "default",
    val controls: MutableList<TouchControl> = mutableListOf()
) {
    fun deepCopy(): TouchLayout =
        TouchLayout(name, controls.map { it.copy() }.toMutableList())

    fun byId(id: String?): TouchControl? =
        controls.firstOrNull { it.id == id }

    fun removeById(id: String): Boolean =
        controls.removeAll { it.id == id }

    /** A fresh unique control id ("c1", "c2", ...). */
    fun newId(): String {
        var n = controls.size + 1
        while (controls.any { it.id == "c$n" }) n++
        return "c$n"
    }

    companion object {
        /** Left stick on the thumb, fire/jump/use on the right, pause top-right. */
        fun default(): TouchLayout = TouchLayout(
            "default", mutableListOf(
                TouchControl("c1", ControlType.STICK, Action.MOVE, "",
                    cx = 0.15f, cy = 0.74f, size = 0.30f, opacity = 0.55f, deadZone = 0.14f),
                TouchControl("c2", ControlType.BUTTON, Action.FIRE, "FIRE",
                    cx = 0.87f, cy = 0.74f, size = 0.17f, opacity = 0.70f),
                TouchControl("c3", ControlType.BUTTON, Action.JUMP, "JUMP",
                    cx = 0.70f, cy = 0.84f, size = 0.14f, opacity = 0.70f),
                TouchControl("c4", ControlType.BUTTON, Action.INTERACT, "USE",
                    cx = 0.88f, cy = 0.52f, size = 0.11f, opacity = 0.60f),
                TouchControl("c5", ControlType.BUTTON, Action.PAUSE, "II",
                    cx = 0.955f, cy = 0.085f, size = 0.07f, opacity = 0.55f)
            )
        )

        /** The default mirrored for left-handed play. */
        fun mirrored(): TouchLayout = default().also { l ->
            l.name = "mirrored"
            l.controls.forEach { it.cx = 1f - it.cx }
        }

        /** Stick + fire + jump only, for one-hand testing. */
        fun minimal(): TouchLayout = TouchLayout(
            "minimal", mutableListOf(
                TouchControl("c1", ControlType.STICK, Action.MOVE, "",
                    cx = 0.15f, cy = 0.76f, size = 0.26f, opacity = 0.50f, deadZone = 0.14f),
                TouchControl("c2", ControlType.BUTTON, Action.FIRE, "FIRE",
                    cx = 0.87f, cy = 0.76f, size = 0.17f, opacity = 0.70f),
                TouchControl("c3", ControlType.BUTTON, Action.JUMP, "JUMP",
                    cx = 0.68f, cy = 0.84f, size = 0.14f, opacity = 0.70f)
            )
        )

        fun named(preset: String): TouchLayout = when (preset) {
            "mirrored" -> mirrored()
            "minimal" -> minimal()
            else -> default()
        }
    }
}
