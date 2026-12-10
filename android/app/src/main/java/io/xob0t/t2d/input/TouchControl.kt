package io.xob0t.t2d.input

/** What a touch control drives in the game. */
enum class Action {
    /** Drives nothing (an unused or not-yet-bound control). */
    NONE,

    /** A stick: feeds the move axes. */
    MOVE,

    JUMP,
    FIRE,
    INTERACT,
    PAUSE
}

/** The two shapes a control can take. */
enum class ControlType { STICK, BUTTON }

/**
 * One element of the touch layout. Positions and size are normalized fractions of the view, so a
 * layout authored on one phone looks right on every other: [cx]/[cy] are fractions of width/height,
 * [size] is the control's diameter as a fraction of the shorter screen side.
 */
data class TouchControl(
    var id: String,
    var type: ControlType,
    var action: Action = Action.NONE,
    var label: String = "",
    var cx: Float = 0.5f,
    var cy: Float = 0.5f,
    var size: Float = 0.16f,
    var opacity: Float = 0.65f,
    var sensitivity: Float = 1.0f,
    var deadZone: Float = 0.12f
) {
    /** Clamps every field into the range the renderer and editor accept. */
    fun sanitize() {
        cx = cx.coerceIn(0f, 1f)
        cy = cy.coerceIn(0f, 1f)
        size = size.coerceIn(MIN_SIZE, MAX_SIZE)
        opacity = opacity.coerceIn(MIN_OPACITY, 1f)
        sensitivity = sensitivity.coerceIn(0.2f, 2.0f)
        deadZone = deadZone.coerceIn(0f, 0.6f)
        if (label.length > LABEL_MAX) label = label.substring(0, LABEL_MAX)
    }

    companion object {
        const val MIN_SIZE = 0.06f
        const val MAX_SIZE = 0.50f
        const val MIN_OPACITY = 0.15f
        const val LABEL_MAX = 8
    }
}
