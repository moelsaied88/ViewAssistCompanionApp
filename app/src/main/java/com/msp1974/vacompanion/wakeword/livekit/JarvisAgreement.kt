package com.msp1974.vacompanion.wakeword.livekit

/** Match only recent scores for this phrase. The primary detector never waits.
 * The companion score is the minimum of its current and three-step average scores.
 * State is local to one uninterrupted subscription. */
internal class JarvisAgreement {
    private val previous = FloatArray(5)
    private val support = FloatArray(3)
    private var frames = 0
    private var hold = 0
    // Secondary evidence, never a detection by itself. Only for a loud
    // background with concordant, sustained level rises on both mic paths.
    var overlapScore: Float? = null
        private set

    var strongOverlap: Boolean = false
        private set

    // Two adjacent LiveKit frames and a sustained independent match.
    // This only requests an acoustic check. Never substitute the other model's score.
    var adaptiveScore: Float? = null
        private set

    // Only for the reference-checked music path. One isolated spike never counts.
    var musicScore: Float? = null
        private set

    // A reply would stop before Home Assistant has a chance to reject a
    // sound-alike. Require a stricter sustained match for this path only.
    var replyConfirmed = false
        private set

    fun observe(primary: Float, other: Float, detected: Boolean): Float? {
        replyConfirmed = false
        overlapScore = null
        strongOverlap = false
        adaptiveScore = null
        musicScore = null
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
        if (frames < 25 || other < 0.88f) return null
        val confidence = minOf(other, support.sum() / 3f)
        val recent = previous.maxOrNull() ?: return null
        if (confidence >= 0.98f && recent >= 0.30f) {
            for (i in 1 until previous.size) {
                val a = previous[(frames + i - 1) % previous.size]
                val b = previous[(frames + i) % previous.size]
                if (minOf(a, b) >= 0.25f && maxOf(a, b) >= 0.30f) {
                    musicScore = maxOf(musicScore ?: 0f, a, b)
                }
            }
        }
        if (confidence >= 0.88f && recent >= 0.60f) {
            overlapScore = recent
            strongOverlap = confidence >= 0.98f
        }
        if (confidence >= 0.97f && recent >= 0.55f) {
            // Iterate in time order. Array neighbours may straddle the oldest/newest seam.
            var prior = false
            for (i in previous.indices) {
                val supported = previous[(frames + i) % previous.size] >= 0.50f
                if (prior && supported) {
                    adaptiveScore = recent
                    break
                }
                prior = supported
            }
        }
        replyConfirmed = confidence >= 0.995f && recent >= 0.42f
        return recent.takeIf { confidence >= 0.99f && it >= 0.32f }
    }

    fun reset() {
        replyConfirmed = false
        overlapScore = null
        strongOverlap = false
        adaptiveScore = null
        musicScore = null
        previous.fill(0f)
        support.fill(0f)
        frames = 0
        hold = 0
    }
}
