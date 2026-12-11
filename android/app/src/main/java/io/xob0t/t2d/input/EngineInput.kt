package io.xob0t.t2d.input

import io.xob0t.t2d.game.NativeEngine

/**
 * Turns the touch overlay's [InputState] into engine key events — the reverse of the present
 * pipeline: controls → `injectKey` → the engine's input queue → Unity's GetKey on the run thread.
 *
 * The bindings are T2D's own, as its input scripts drive them (the t2d scripts under
 * `scripts/input/`):
 * arrows = walk and menu navigation, X = jump / confirm, Z = shoot, Return = menu confirm,
 * P = pause. Edges only: each press and release is one event, so Unity's GetKeyDown reads it for
 * exactly one frame, as with a real keyboard.
 *
 * The render thread calls [sync] once per display frame; the engine thread picks the events up at
 * its next `begin_frame`. Touch contacts are not forwarded: the game's scripts prove it reads the
 * keyboard, and keys cover every control the layout has.
 */
object EngineInput {

    /** GameActivity sets this with the engine mode; off (demo scene) releases everything. */
    @Volatile
    var enabled = false

    private class Key(val name: String) {
        var down = false
    }

    // moveY: the stick's y grows downward on screen, so up is negative (TouchControlsView).
    private val left = Key("LeftArrow")
    private val right = Key("RightArrow")
    private val up = Key("UpArrow")
    private val downKey = Key("DownArrow")
    private val jump = Key("X")
    private val fire = Key("Z")
    private val use = Key("Return")
    private val pause = Key("P")

    private val keys = arrayOf(left, right, up, downKey, jump, fire, use, pause)

    /** Diff [state] into key edges. Render thread, once per display frame. */
    fun sync(state: InputState) {
        if (!enabled || !NativeEngine.isLoaded) {
            releaseAll()
            return
        }
        apply(left, state.moveX < -0.5f)
        apply(right, state.moveX > 0.5f)
        apply(up, state.moveY < -0.5f)
        apply(downKey, state.moveY > 0.5f)
        apply(jump, state.jump)
        apply(fire, state.fire)
        apply(use, state.interact)
        apply(pause, state.pause)
    }

    /** Release every key the engine still holds (activity pause, engine stop, demo fallback). */
    fun releaseAll() {
        for (k in keys) apply(k, false)
    }

    private fun apply(k: Key, pressed: Boolean) {
        if (pressed == k.down) return
        k.down = pressed
        NativeEngine.injectKey(k.name, pressed)
    }
}
