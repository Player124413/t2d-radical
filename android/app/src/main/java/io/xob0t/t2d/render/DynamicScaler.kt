package io.xob0t.t2d.render

import io.xob0t.t2d.settings.RenderConfig
import kotlin.math.max
import kotlin.math.min

/**
 * Keeps the frame rate locked by trading pixels instead of dropping frames.
 *
 * Only the AUTO preset adapts: when the rolling p95 frame time exceeds the budget (+12 %) the
 * render scale steps down 10 % (floor 0.55, never above the preset's ceiling), and when there is
 * headroom (−10 % of budget) it creeps back up. Cooldowns in frames stop it oscillating: down is
 * reacted to within a second, up only after two clean seconds, and every change is reported so the
 * stats overlay shows the current scale.
 */
class DynamicScaler {
    var scale: Float = 1f
        private set

    fun configure(config: RenderConfig) {
        if (!config.adaptive) {
            scale = config.baseScale
            return
        }
        scale = scale.coerceIn(MIN_SCALE, config.maxScale)
    }

    /**
     * @param p95 rolling p95 frame time in nanos, or -1 when the window is not full yet
     */
    fun update(p95: Long, config: RenderConfig) {
        if (!config.adaptive) {
            scale = config.baseScale
            return
        }
        if (p95 <= 0) return
        if (cooldown > 0) {
            cooldown--
            return
        }
        val budget = config.frameBudgetNanos
        when {
            p95 > budget + budget / 8 -> {
                scale = max(MIN_SCALE, scale * 0.90f)
                cooldown = COOLDOWN_DOWN
            }
            p95 < budget - budget / 10 && scale < config.maxScale -> {
                scale = min(config.maxScale, scale * 1.05f)
                cooldown = COOLDOWN_UP
            }
        }
    }

    private var cooldown = 0

    private companion object {
        const val MIN_SCALE = 0.55f
        const val COOLDOWN_DOWN = 45   // ~0.75 s at 60 fps
        const val COOLDOWN_UP = 120    // ~2 s at 60 fps
    }
}
