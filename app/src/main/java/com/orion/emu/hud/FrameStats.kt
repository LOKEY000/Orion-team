package com.orion.emu.hud

/**
 * The times of the game's recent frames. Frames arrive on the X server's thread, readings are taken on the UI thread.
 */
class FrameStats(private val capacity: Int = 1200) {

    data class Reading(
        /** Frames per second over the last second. */
        val fps: Float,
        /** The mean of the slowest 1% of frames of the last ten seconds, as frames per second. */
        val low: Float,
        /** The most recent frame times in milliseconds, oldest first. */
        val times: FloatArray,
    )

    private val stamps = LongArray(capacity)
    private var next = 0
    private var count = 0

    @Synchronized
    fun frame(nanos: Long) {
        stamps[next] = nanos
        next = (next + 1) % capacity
        if (count < capacity) count++
    }

    @Synchronized
    fun clear() {
        next = 0
        count = 0
    }

    /** Null until two frames have been seen within the last second: a game that stands still has no frame rate. */
    @Synchronized
    fun read(now: Long, graph: Int = 60): Reading? {
        if (count < 2) return null
        fun stamp(back: Int) = stamps[(next - 1 - back + capacity * 2) % capacity]
        var recent = 0
        while (recent < count && now - stamp(recent) <= SECOND) recent++
        if (recent < 2) return null
        // frames per second from the span the frames cover, so that a half-filled second does not read low
        val span = stamp(0) - stamp(recent - 1)
        // a long wait since the newest frame counts against the rate
        val stalled = (now - stamp(0) - span / (recent - 1)).coerceAtLeast(0)
        val fps = (recent - 1) * SECOND.toFloat() / (span + stalled).coerceAtLeast(1)

        var window = 1
        while (window < count && now - stamp(window) <= 10 * SECOND) window++
        val durations = FloatArray(window - 1) { (stamp(it) - stamp(it + 1)) / 1_000_000f }
        val times = FloatArray(minOf(graph, durations.size)) { durations[minOf(graph, durations.size) - 1 - it] }
        durations.sort()
        val slowest = maxOf(1, durations.size / 100)
        var sum = 0f
        for (i in durations.size - slowest until durations.size) sum += durations[i]
        val low = if (sum > 0f) 1000f * slowest / sum else fps
        return Reading(fps, low, times)
    }

    data class WindowStats(
        val frameCount: Int,
        val fps: Float,
        val p50Ms: Float,
        val p95Ms: Float,
        val maxMs: Float,
        val hitches50Ms: Int,
        val freezes150Ms: Int,
    )

    @Synchronized
    fun readWindow(fromNanos: Long, untilNanos: Long): WindowStats? {
        if (count < 2 || untilNanos <= fromNanos) return null
        fun stamp(back: Int) = stamps[(next - 1 - back + capacity * 2) % capacity]
        val durs = ArrayList<Float>()
        var i = 0
        while (i < count - 1) {
            val newer = stamp(i)
            val older = stamp(i + 1)
            if (newer <= fromNanos) break
            if (newer <= untilNanos && older > 0L) {
                val dtMs = (newer - older) / 1_000_000f
                if (dtMs > 0f && dtMs < 30_000f) durs.add(dtMs)
            }
            i++
        }
        if (durs.isEmpty()) return null
        durs.sort()
        val elapsedMs = (untilNanos - fromNanos) / 1_000_000f
        val fps = if (elapsedMs > 0f) durs.size * 1000f / elapsedMs else 0f
        val p50 = durs[durs.size / 2]
        val p95Idx = ((durs.size - 1) * 0.95).toInt().coerceIn(0, durs.lastIndex)
        val p95 = durs[p95Idx]
        val maxMs = durs.last()
        var hitches = 0
        var freezes = 0
        for (dt in durs) {
            if (dt >= 50f) hitches++
            if (dt >= 150f) freezes++
        }
        return WindowStats(durs.size, fps, p50, p95, maxMs, hitches, freezes)
    }

    private companion object {
        const val SECOND = 1_000_000_000L
    }
}
