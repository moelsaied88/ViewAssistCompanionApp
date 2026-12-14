package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels

/** Only a strong LiveKit near miss during local playback may request server verification.
 * Require sustained foreground energy on both sides of the echo canceller. A high raw
 * level alone can just be our own loudspeaker. Never lower the stored threshold.
 */
object PlaybackWake {
    fun eligible(score: Float, threshold: Float): Boolean =
        threshold in 0f..1f && score >= maxOf(0.80f, threshold - 0.07f) && score < threshold

    fun foreground(raw: WakeLevels, processed: WakeLevels): Boolean =
        (raw.rise ?: MISSING_DB) >= 7f && (processed.rise ?: MISSING_DB) >= 8f &&
            (processed.speech ?: MISSING_DB) >= -36f

    // Independent evidence for a missed primary wake. Both paths require a foreground
    // rise, so a muted, gated or stationary loudspeaker cannot supply the missing score.
    fun paired(raw: WakeLevels, processed: WakeLevels, playing: Boolean): Boolean =
        (raw.speech ?: MISSING_DB) >= -48f &&
            (raw.rise ?: MISSING_DB) >= 6f &&
            (processed.speech ?: MISSING_DB) >= -36f &&
            (processed.rise ?: MISSING_DB) >= 6f &&
            (!playing || foreground(raw, processed))

    private const val MISSING_DB = -120f
}
