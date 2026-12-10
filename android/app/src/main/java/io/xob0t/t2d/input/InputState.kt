package io.xob0t.t2d.input

/**
 * The per-frame input snapshot the render thread reads. Written only by the UI thread (the touch
 * view), read only by the render thread; each field is a volatile scalar so a frame always sees a
 * consistent-enough set without locks, allocations or any work on the hot path.
 */
class InputState {
    @Volatile var moveX: Float = 0f
    @Volatile var moveY: Float = 0f
    @Volatile var jump: Boolean = false
    @Volatile var fire: Boolean = false
    @Volatile var interact: Boolean = false
    @Volatile var pause: Boolean = false

    fun clear() {
        moveX = 0f
        moveY = 0f
        jump = false
        fire = false
        interact = false
        pause = false
    }
}
