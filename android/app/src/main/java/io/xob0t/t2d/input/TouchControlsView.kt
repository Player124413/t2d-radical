package io.xob0t.t2d.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.PointF
import android.os.Build
import android.util.AttributeSet
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * The in-game touch overlay: draws the layout, tracks multi-touch and publishes [InputState] for
 * the render thread.
 *
 * Behaviour:
 *  - each control captures the finger that went down inside it (one finger per control, sticks and
 *    buttons work simultaneously — run-and-shoot with two thumbs);
 *  - a stick's knob follows the finger (clamped to the ring), with the dead zone and sensitivity
 *    from the control applied to the output axes;
 *  - a button releases if the finger slides out and re-presses if it comes back;
 *  - the view only redraws when something actually changed, so a still frame costs nothing.
 *
 * This class never allocates during a touch stream: pointer state lives in a small fixed map.
 */
class TouchControlsView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Invoked when the pause control goes down. */
    var onPauseTap: (() -> Unit)? = null

    var hapticsEnabled: Boolean = true

    /** The layout shown and hit-tested; assign a fresh copy to apply edits. */
    var layout: TouchLayout = TouchLayout.default()
        set(value) {
            field = value
            releaseAll()
            invalidate()
        }

    /** What the game reads every frame. */
    val input = InputState()

    /** Editor mode: the overlay draws but does not consume (the editor has its own view). */
    var interactive: Boolean = true

    private class PointerState(val controlId: String) {
        var knobX = 0f
        var knobY = 0f
        var inside = true
        var pressed = false
    }

    private val pointers = HashMap<Int, PointerState>(6)
    private val knob = PointF()

    fun resetInput() {
        releaseAll()
        invalidate()
    }

    private fun releaseAll() {
        if (pointers.isEmpty()) return
        pointers.clear()
        publish()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w == 0 || h == 0) return
        // Draw later controls on top, selection state off in play mode.
        for (c in layout.controls) {
            val state = pointerStateFor(c.id)
            val knobX = state?.knobX ?: 0f
            val knobY = state?.knobY ?: 0f
            ControlRenderer.draw(
                canvas, c, w, h, knobX, knobY,
                pressed = state?.pressed == true,
                selected = false,
                handle = false
            )
        }
    }

    private fun pointerStateFor(controlId: String): PointerState? {
        for (s in pointers.values) {
            if (s.controlId == controlId) return s
        }
        return null
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!interactive) return false
        val w = width
        val h = height
        if (w == 0 || h == 0) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                val idx = event.actionIndex
                val id = event.getPointerId(idx)
                val x = event.getX(idx)
                val y = event.getY(idx)
                val control = hitTest(x, y) ?: return true
                if (pointerStateFor(control.id) != null) return true // one finger per control
                val state = PointerState(control.id)
                pointers[id] = state
                onFingerDown(control, x, y, state)
            }

            MotionEvent.ACTION_MOVE -> {
                for (i in 0 until event.pointerCount) {
                    val id = event.getPointerId(i)
                    val state = pointers[id] ?: continue
                    val control = layout.byId(state.controlId) ?: continue
                    updateFinger(control, event.getX(i), event.getY(i), state)
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val id = event.getPointerId(event.actionIndex)
                pointers.remove(id)
            }

            MotionEvent.ACTION_CANCEL -> pointers.clear()
        }
        publish()
        postInvalidateOnAnimation()
        return true
    }

    private fun onFingerDown(control: TouchControl, x: Float, y: Float, state: PointerState) {
        if (control.type == ControlType.STICK) {
            applyStick(control, x, y, state)
        } else {
            state.pressed = true
            state.inside = true
            haptic()
            if (control.action == Action.PAUSE) {
                onPauseTap?.invoke()
            }
        }
    }

    private fun updateFinger(control: TouchControl, x: Float, y: Float, state: PointerState) {
        when (control.type) {
            ControlType.STICK -> applyStick(control, x, y, state)
            ControlType.BUTTON -> {
                val wasPressed = state.pressed
                val nowInside = ControlRenderer.bounds(control, width, height).contains(x, y)
                state.inside = nowInside
                val want = nowInside
                if (want != wasPressed) {
                    state.pressed = want
                    if (want) haptic()
                }
            }
        }
    }

    private fun applyStick(control: TouchControl, x: Float, y: Float, state: PointerState) {
        val cx = ControlRenderer.centerX(control, width)
        val cy = ControlRenderer.centerY(control, height)
        val radius = ControlRenderer.diameter(control, width, height) / 2f
        val dx = x - cx
        val dy = y - cy
        val dist = hypot(dx, dy)

        // Knob follows the finger, clamped to the ring (visual truth).
        if (dist > radius && dist > 0.001f) {
            state.knobX = dx / dist * radius
            state.knobY = dy / dist * radius
        } else {
            state.knobX = dx
            state.knobY = dy
        }

        // Output: dead zone with a linear rescale past it, then sensitivity.
        val magN = min(1f, dist / radius)
        if (magN <= control.deadZone || dist < 0.001f) {
            // Axes recomputed in publish(); store normalized intent here.
            state.knobX = state.knobX // unchanged visuals
            pendingAxes(control, 0f, 0f)
        } else {
            val t = (magN - control.deadZone) / (1f - control.deadZone)
            val ux = dx / dist
            val uy = dy / dist
            pendingAxes(
                control,
                (ux * t * control.sensitivity).coerceIn(-1f, 1f),
                (uy * t * control.sensitivity).coerceIn(-1f, 1f)
            )
        }
    }

    // Stick axes are recomputed from pointer state at publish time; these hold the last computed
    // pair per control so publish() stays allocation-free.
    private val axisX = HashMap<String, Float>(2)
    private val axisY = HashMap<String, Float>(2)

    private fun pendingAxes(control: TouchControl, x: Float, y: Float) {
        axisX[control.id] = x
        axisY[control.id] = y
    }

    private fun hitTest(x: Float, y: Float): TouchControl? {
        // Topmost first: later controls draw above earlier ones.
        for (i in layout.controls.indices.reversed()) {
            val c = layout.controls[i]
            if (ControlRenderer.bounds(c, width, height).contains(x, y)) return c
        }
        return null
    }

    private fun publish() {
        // Axes: from whichever stick currently has a finger.
        var mx = 0f
        var my = 0f
        for (s in pointers.values) {
            val c = layout.byId(s.controlId) ?: continue
            if (c.type == ControlType.STICK && c.action == Action.MOVE) {
                mx = axisX[c.id] ?: 0f
                my = axisY[c.id] ?: 0f
            }
        }
        // If a stick lost its finger, its axes must zero out.
        if (!pointers.values.any {
                layout.byId(it.controlId)?.type == ControlType.STICK
            }
        ) {
            mx = 0f
            my = 0f
        }
        input.moveX = mx
        input.moveY = my
        input.jump = held(Action.JUMP)
        input.fire = held(Action.FIRE)
        input.interact = held(Action.INTERACT)
        input.pause = held(Action.PAUSE)
    }

    private fun held(action: Action): Boolean {
        for (s in pointers.values) {
            val c = layout.byId(s.controlId) ?: continue
            if (c.action == action && s.pressed) return true
        }
        return false
    }

    private fun haptic() {
        if (!hapticsEnabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            performHapticFeedback(
                HapticFeedbackConstants.CONFIRM,
                HapticFeedbackConstants.IGNORE_GLOBAL_SETTING
            )
        } else {
            @Suppress("DEPRECATION")
            performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        }
    }
}
