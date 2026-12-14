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

    private const val MISSING_DB = -120f
}
