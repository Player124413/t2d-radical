package io.xob0t.t2d.render

/**
 * A fixed ring of frame intervals (nanoseconds) with a cheap percentile read. No allocation per
 * frame: the ring is preallocated and the snapshot copies only when something asks (once a second).
 */
class FrameStats(private val capacity: Int = 240) {
    private val ring = LongArray(capacity)
    private var count = 0
    private var next = 0

    fun onFrame(intervalNanos: Long) {
        ring[next] = intervalNanos
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    /** Rolling p95 of the last window, or -1 until enough frames are in. */
    fun p95(): Long = percentile(0.95f)

    fun percentile(p: Float): Long {
        if (count < capacity / 2) return -1L
        val copy = java.util.Arrays.copyOf(ring, count)
        java.util.Arrays.sort(copy)
        val idx = ((copy.size - 1) * p).toInt().coerceIn(0, copy.lastIndex)
        return copy[idx]
    }

    fun snapshot(): Snapshot {
        if (count == 0) return Snapshot(0f, 0f, 0f)
        val copy = java.util.Arrays.copyOf(ring, count)
        java.util.Arrays.sort(copy)
        var sum = 0L
        for (v in copy) sum += v
        val avg = sum / copy.size
        fun at(p: Float): Float {
            val i = ((copy.size - 1) * p).toInt().coerceIn(0, copy.lastIndex)
            return copy[i] / 1_000_000f
        }
        return Snapshot(
            fps = if (avg > 0) 1_000_000_000f / avg else 0f,
            p50Ms = at(0.50f),
            p95Ms = at(0.95f)
        )
    }

    data class Snapshot(val fps: Float, val p50Ms: Float, val p95Ms: Float)
}
