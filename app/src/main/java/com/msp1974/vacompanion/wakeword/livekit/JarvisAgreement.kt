package com.msp1974.vacompanion.wakeword.livekit

/** Match only recent scores for this phrase. The primary detector never waits.
 * The companion score is the minimum of its current and three-step average scores.
 * State is local to one uninterrupted subscription. */
internal class JarvisAgreement {
    private val previous = FloatArray(5)
    private val support = FloatArray(3)
    private var frames = 0
    private var hold = 0

    fun observe(primary: Float, other: Float, detected: Boolean): Float? {
        if (primary !in 0f..1f || other !in 0f..1f) {
            reset()
            return null
        }
        previous[frames % previous.size] = primary
        support[frames % support.size] = other
        frames++
        if (detected) hold = 25
        if (hold > 0) {
            hold--
            return null
        }
        // The embedding and classifier both need real, contiguous audio history.
        if (frames < 25 || other < 0.99f || support.sum() / 3f < 0.99f) return null
        return previous.maxOrNull()?.takeIf { it >= 0.32f }
    }

    fun reset() {
        previous.fill(0f)
        support.fill(0f)
        frames = 0
        hold = 0
    }
}
