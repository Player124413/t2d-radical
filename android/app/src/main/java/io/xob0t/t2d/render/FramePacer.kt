package io.xob0t.t2d.render

import java.util.concurrent.locks.LockSupport
import kotlin.math.abs

/**
 * Holds the frame loop at the target rate.
 *
 * Two modes, picked from the display's refresh rate:
 *  - **vsync mode** — when the panel already runs at the target (60 Hz panel, 60 FPS target), the
 *    EGL swap interval is 1 and the driver paces us: the lowest-jitter, lowest-power path.
 *  - **grid mode** — otherwise (a 90/120 Hz panel, or a 30 FPS target) the interval is 0 and this
 *    paces on a nanosecond grid: coarse `parkNanos` for the bulk of the wait, a short spin over the
 *    last fraction of a millisecond so the swap lands within ~0.2 ms of the slot.
 *
 * If a frame overruns badly the grid re-syncs instead of trying to catch up (no death spiral).
 */
class FramePacer(val targetFps: Int, refreshHz: Float) {
    val targetNanos: Long = 1_000_000_000L / targetFps.coerceIn(15, 240)

    /** True when eglSwapInterval(1) alone already holds the target rate. */
    val useVsync: Boolean = abs(refreshHz - targetFps) <= 2.5f

    private var nextDeadline = 0L

    fun pace() {
        if (useVsync) return
        val now = System.nanoTime()
        if (nextDeadline == 0L) {
            nextDeadline = now + targetNanos
            return
        }
        nextDeadline += targetNanos
        val remaining = nextDeadline - now
        if (remaining < -2 * targetNanos) {
            // Fell behind by more than two frames: resync to now rather than burst.
            nextDeadline = now
            return
        }
        if (remaining > SPIN_WINDOW + PARK_MARGIN) {
            LockSupport.parkNanos(remaining - SPIN_WINDOW)
        }
        // Final approach: short spin so the swap lands close to the grid point.
        while (System.nanoTime() < nextDeadline) {
            // busy-wait < SPIN_WINDOW
        }
    }

    private companion object {
        const val SPIN_WINDOW = 600_000L      // 0.6 ms
        const val PARK_MARGIN = 150_000L      // never park for less than this
    }
}
