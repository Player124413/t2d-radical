package io.xob0t.t2d.input

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import kotlin.math.hypot
import kotlin.math.min

/**
 * The editor's preview canvas: tap to select, drag to move, drag the corner handle (or pinch) to
 * resize, with optional grid snapping. It edits a layout in place; the activity decides whether to
 * persist it (Save) or throw it away (Cancel).
 *
 * Geometry is the same normalized system the overlay uses, so what you arrange here is exactly
 * what plays on the phone.
 */
class TouchEditorView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** The layout under edit (the activity hands over a deep copy). */
    var layout: TouchLayout = TouchLayout.default()
        set(value) {
            field = value
            selectedId = null
            onSelectionChanged?.invoke(null)
            invalidate()
        }

    var selectedId: String? = null
        private set

    var snapToGrid: Boolean = true

    /** Fired after any structural change (move/resize/add/delete), for panel refresh. */
    var onLayoutChanged: (() -> Unit)? = null

    var onSelectionChanged: ((TouchControl?) -> Unit)? = null

    private enum class Drag { NONE, MOVE, RESIZE }

    private var drag = Drag.NONE
    private var dragId: String? = null
    private var grabDX = 0f
    private var grabDY = 0f

    // Pinch (two-finger resize) state.
    private var pinchStartDist = 0f
    private var pinchStartSize = 0f
    private var pinchId = -1
    private var moveId = -1

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(28, 255, 255, 255)
        strokeWidth = 1f
    }

    fun select(id: String?) {
        selectedId = if (id != null && layout.byId(id) != null) id else null
        onSelectionChanged?.invoke(layout.byId(selectedId))
        invalidate()
    }

    fun selected(): TouchControl? = layout.byId(selectedId)

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width
        val h = height
        if (w == 0 || h == 0) return

        // Grid.
        val step = gridStepPx()
        var x = 0f
        while (x <= w) {
            canvas.drawLine(x, 0f, x, h.toFloat(), gridPaint)
            x += step
        }
        var y = 0f
        while (y <= h) {
            canvas.drawLine(0f, y, w.toFloat(), y, gridPaint)
            y += step
        }

        val sel = selectedId
        for (c in layout.controls) {
            ControlRenderer.draw(
                canvas, c, w, h,
                knobX = 0f, knobY = 0f,
                pressed = false,
                selected = c.id == sel,
                handle = c.id == sel
            )
        }
    }

    private fun gridStepPx(): Float {
        val base = resources.displayMetrics.density * 24f
        return base
    }

    private fun snap(v: Float, step: Float): Float =
        if (snapToGrid) Math.round(v / step) * step else v

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val w = width
        val h = height
        if (w == 0 || h == 0) return false

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.getX(0)
                val y = event.getY(0)
                // Resize handle of the selected control first.
                val sel = selected()
                if (sel != null && onHandle(sel, x, y)) {
                    drag = Drag.RESIZE
                    dragId = sel.id
                    return true
                }
                val hit = hitTest(x, y)
                if (hit != null) {
                    select(hit.id)
                    drag = Drag.MOVE
                    dragId = hit.id
                    val cx = ControlRenderer.centerX(hit, w)
                    val cy = ControlRenderer.centerY(hit, h)
                    grabDX = x - cx
                    grabDY = y - cy
                    return true
                }
                select(null)
                return true
            }

            MotionEvent.ACTION_POINTER_DOWN -> {
                if (event.pointerCount >= 2) {
                    val sel = selected() ?: return true
                    // Two fingers on the selected control → pinch resize.
                    if (within(sel, event.getX(0), event.getY(0)) ||
                        within(sel, event.getX(1), event.getY(1))
                    ) {
                        drag = Drag.NONE
                        pinchId = 1
                        moveId = -1
                        pinchStartDist = dist(event)
                        pinchStartSize = sel.size
                    }
                }
                true
            }

            MotionEvent.ACTION_MOVE -> {
                val sel = selected()
                if (event.pointerCount >= 2 && sel != null && pinchStartDist > 0f) {
                    val d = dist(event)
                    if (d > 1f) {
                        val scale = d / pinchStartDist
                        sel.size = (pinchStartSize * scale)
                            .coerceIn(TouchControl.MIN_SIZE, TouchControl.MAX_SIZE)
                        changed()
                    }
                    return true
                }
                if (drag == Drag.MOVE && dragId != null && event.pointerCount >= 1) {
                    val c = layout.byId(dragId) ?: return true
                    val x = event.getX(0) - grabDX
                    val y = event.getY(0) - grabDY
                    val step = gridStepPx()
                    c.cx = (snap(x, step) / w).coerceIn(0f, 1f)
                    c.cy = (snap(y, step) / h).coerceIn(0f, 1f)
                    changed()
                    return true
                }
                if (drag == Drag.RESIZE && dragId != null) {
                    val c = layout.byId(dragId) ?: return true
                    val d = hypot(event.getX(0) - ControlRenderer.centerX(c, w),
                        event.getY(0) - ControlRenderer.centerY(c, h))
                    c.size = (2f * d / min(w, h))
                        .coerceIn(TouchControl.MIN_SIZE, TouchControl.MAX_SIZE)
                    changed()
                    return true
                }
            }

            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                drag = Drag.NONE
                dragId = null
                pinchStartDist = 0f
                pinchId = -1
                moveId = -1
                changed()
            }

            MotionEvent.ACTION_POINTER_UP -> {
                if (event.getPointerId(event.actionIndex) == pinchId) {
                    pinchStartDist = 0f
                    pinchId = -1
                }
            }
        }
        return true
    }

    private fun changed() {
        invalidate()
        onLayoutChanged?.invoke()
    }

    private fun dist(event: MotionEvent): Float =
        hypot(event.getX(0) - event.getX(1), event.getY(0) - event.getY(1))

    private fun within(c: TouchControl, x: Float, y: Float): Boolean =
        ControlRenderer.bounds(c, width, height).contains(x, y)

    private fun onHandle(c: TouchControl, x: Float, y: Float): Boolean {
        val cx = ControlRenderer.centerX(c, width)
        val cy = ControlRenderer.centerY(c, height)
        val r = ControlRenderer.diameter(c, width, height) / 2f
        return hypot(x - (cx + r), y - (cy + r)) <= HANDLE_RADIUS_PX
    }

    private fun hitTest(x: Float, y: Float): TouchControl? {
        for (i in layout.controls.indices.reversed()) {
            val c = layout.controls[i]
            if (ControlRenderer.bounds(c, width, height).contains(x, y)) return c
        }
        return null
    }

    private companion object {
        const val HANDLE_RADIUS_PX = 34f
    }
}
