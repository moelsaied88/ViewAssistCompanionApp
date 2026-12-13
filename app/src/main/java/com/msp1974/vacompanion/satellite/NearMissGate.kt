package com.msp1974.vacompanion.satellite

import kotlin.math.max

/**
 * Spots a "near miss": a wake word score that came close to the threshold without reaching it.
 * The device reports one so that, if another device heard the wake word, the loudest can still
 * answer even when it was the one that barely missed (see [com.msp1974.vacompanion.broadcasts.WakeWordArbiter]).
 *
 * One per wake word at most every [cooldownMs], and none just after a detection (the tail of a
 * word already acted on is not a new near miss). Pure logic: the caller passes the time.
 */
class NearMissGate(private val cooldownMs: Long = DEFAULT_COOLDOWN_MS) {

    companion object {
        const val DEFAULT_COOLDOWN_MS = 2000L

        /** How far under the threshold a score may be and still count as near. */
        const val MARGIN = 0.2f

        /** No score under this counts as near, however low the threshold. */
        const val MIN_SCORE = 0.45f

        /** The lowest score that counts as near for [threshold]. */
        fun floor(threshold: Float): Float = max(threshold - MARGIN, MIN_SCORE)
    }

    private val last = HashMap<String, Long>()

    /** True if [score] is a new near miss of [wakeWordId] at [threshold]. */
    fun onScore(wakeWordId: String, score: Float, threshold: Float, nowMs: Long): Boolean {
        if (score >= threshold || score < floor(threshold)) return false
        val previous = last[wakeWordId]
        if (previous != null && nowMs - previous < cooldownMs) return false
        last[wakeWordId] = nowMs
        return true
    }

    /** The wake word was detected (or calibrated on): no near miss of it for a while. */
    fun onDetected(wakeWordId: String, nowMs: Long) {
        last[wakeWordId] = nowMs
    }
}
