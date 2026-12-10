package io.xob0t.t2d.input

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import kotlin.math.min

/**
 * Shared drawing for touch controls, used by both the live overlay and the editor. All paint is
 * computed from the control's own size, so every element scales with the screen and with the
 * size the player set — no per-control resources, no per-frame allocations beyond a Path reused
 * from the object's own storage (UI thread only).
 */
object ControlRenderer {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }
    private val rectF = RectF()
    private val roundPath = Path()

    /** Control diameter in px: a fraction of the shorter screen side. */
    fun diameter(c: TouchControl, w: Int, h: Int): Float =
        c.size * min(w, h)

    fun centerX(c: TouchControl, w: Int): Float = c.cx * w

    fun centerY(c: TouchControl, h: Int): Float = c.cy * h

    fun bounds(c: TouchControl, w: Int, h: Int): RectF {
        val d = diameter(c, w, h)
        val cx = centerX(c, w)
        val cy = centerY(c, h)
        rectF.set(cx - d / 2, cy - d / 2, cx + d / 2, cy + d / 2)
        return rectF
    }

    /**
     * Draws one control.
     *
     * @param knobX knob offset from the center in px (sticks only)
     * @param pressed whether a finger currently holds it
     * @param selected editor selection ring
     * @param handle editor resize handle
     */
    fun draw(
        canvas: Canvas,
        c: TouchControl,
        w: Int,
        h: Int,
        knobX: Float,
        knobY: Float,
        pressed: Boolean,
        selected: Boolean,
        handle: Boolean
    ) {
        val d = diameter(c, w, h)
        val cx = centerX(c, w)
        val cy = centerY(c, h)
        val alpha = (c.opacity * 255).toInt().coerceIn(38, 255)
        val radius = d / 2

        when (c.type) {
            ControlType.STICK -> {
                // Ring + faint fill.
                fillPaint.color = Color.argb((alpha * 0.22f).toInt(), 255, 255, 255)
                canvas.drawCircle(cx, cy, radius, fillPaint)
                strokePaint.color = Color.argb((alpha * 0.75f).toInt(), 255, 255, 255)
                strokePaint.strokeWidth = (d * 0.035f).coerceAtLeast(2f)
                canvas.drawCircle(cx, cy, radius - strokePaint.strokeWidth / 2, strokePaint)

                // Knob.
                val knobR = d * 0.26f
                fillPaint.color = Color.argb((alpha * if (pressed) 0.95f else 0.80f).toInt(),
                    229, 57, 53)
                canvas.drawCircle(cx + knobX, cy + knobY, knobR, fillPaint)
                strokePaint.color = Color.argb((alpha * 0.9f).toInt(), 255, 255, 255)
                strokePaint.strokeWidth = (d * 0.02f).coerceAtLeast(1.5f)
                canvas.drawCircle(cx + knobX, cy + knobY, knobR, strokePaint)
            }

            ControlType.BUTTON -> {
                rectF.set(cx - radius, cy - radius, cx + radius, cy + radius)
                val corner = d * 0.24f
                fillPaint.color = if (pressed) {
                    Color.argb((alpha * 0.92f).toInt(), 229, 57, 53)
                } else {
                    Color.argb((alpha * 0.60f).toInt(), 16, 22, 30)
                }
                canvas.drawRoundRect(rectF, corner, corner, fillPaint)
                strokePaint.color = Color.argb((alpha * 0.85f).toInt(), 255, 255, 255)
                strokePaint.strokeWidth = (d * 0.035f).coerceAtLeast(2f)
                canvas.drawRoundRect(
                    rectF,
                    corner, corner,
                    strokePaint
                )
                if (c.label.isNotEmpty()) {
                    textPaint.color = Color.argb((alpha * 0.95f).toInt(), 255, 255, 255)
                    textPaint.textSize = d * 0.26f
                    val textY = cy - (textPaint.ascent() + textPaint.descent()) / 2
                    canvas.drawText(c.label, cx, textY, textPaint)
                }
            }
        }

        if (selected) {
            strokePaint.color = Color.parseColor("#4FC3F7")
            strokePaint.strokeWidth = 3f
            rectF.set(cx - radius - 4, cy - radius - 4, cx + radius + 4, cy + radius + 4)
            canvas.drawRoundRect(rectF, d * 0.24f, d * 0.24f, strokePaint)
        }
        if (handle) {
            val hx = cx + radius
            val hy = cy + radius
            fillPaint.color = Color.parseColor("#4FC3F7")
            canvas.drawCircle(hx, hy, 14f, fillPaint)
            strokePaint.color = Color.WHITE
            strokePaint.strokeWidth = 2f
            canvas.drawCircle(hx, hy, 14f, strokePaint)
        }
    }
}
