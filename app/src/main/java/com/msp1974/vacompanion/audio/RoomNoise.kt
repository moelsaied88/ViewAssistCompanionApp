package com.msp1974.vacompanion.audio

/** A room-specific rolling noise estimate. Only 96 quarter-second RMS levels.
 * The newest two seconds never train the estimate for the current wake.
 * Owned by MicLevelMonitor under its lock. No samples or profile are persisted.
 */
internal class RoomNoise {
    private val history = FloatArray(96)
    private var next = 0
    private var count = 0
    private var ms = 0f
    private var energy = 0.0

    fun add(power: Double, durationMs: Float) {
        if (!power.isFinite() || power < 0 || durationMs !in 0.01f..1000f) return
        var time = durationMs
        while (time > 0f) {
            val slice = minOf(250f - ms, time)
            energy += power * slice
            ms += slice
            time -= slice
            if (ms >= 250f) {
                history[next] = (10 * kotlin.math.log10(energy / 250 + 1e-12)).toFloat()
                next = (next + 1) % history.size
                count = minOf(count + 1, history.size)
                energy = 0.0
                ms = 0f
            }
        }
    }

    fun reset() {
        next = 0
        count = 0
        ms = 0f
        energy = 0.0
        history.fill(0f)
    }

    // Require 10 s of observations, including the excluded phrase. Ignore
    // isolated sounds and stop penalising an old TV session after a quiet gap.
    fun floor(ambient: Float?): Float? {
        if (ambient == null || !ambient.isFinite() || count < 40 || ambient < -65f) return ambient
        val past = FloatArray(count - 8) { history[(next + history.size - 9 - it) % history.size] }
        past.sort()
        val upper = past[(past.size - 1) * 3 / 4]
        if (upper < -55f || upper - ambient > 16f) return ambient
        return maxOf(ambient, minOf(upper - 2f, ambient + 4f))
    }
}
