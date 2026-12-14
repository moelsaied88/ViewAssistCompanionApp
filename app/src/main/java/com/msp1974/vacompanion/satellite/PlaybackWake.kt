package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection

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

    /** Loud local music can mask the raw lift even when cancellation leaves
     * a clear nearby voice. Require paired evidence and a stronger clean lift.
     */
    fun maskedVoice(raw: WakeLevels, processed: WakeLevels, primary: Float): Boolean =
        primary in 0.66f..1f && (raw.speech ?: MISSING_DB) >= -38f &&
            (raw.rise ?: MISSING_DB) in 3f..7f && (processed.rise ?: MISSING_DB) >= 14f &&
            (processed.speech ?: MISSING_DB) >= -30f

    // Agreement carries the recent LiveKit score, never the companion's much
    // higher confidence. A recovered candidate must still win and be verified.
    fun recoverPair(
        event: WakeWordDetection, raw: WakeLevels, processed: WakeLevels, playing: Boolean
    ): WakeWordDetection? {
        val recent = event.companionScore ?: return null
        if (event.wakeWordId != "hey_jarvis" || event.detected || recent !in 0.32f..1f ||
            event.score !in 0f..1f || (!paired(raw, processed, playing) &&
                !(playing && maskedVoice(raw, processed, recent)))) return null
        return event.copy(score = maxOf(event.score, recent), verifyPair = true)
    }

    /** Complement the strict pair only with a strong primary near miss. No
     * shortcut in quiet or on a single path. For stricter configurations
     * require a sustained 0.98 secondary score alongside a 0.75 primary.
     * The highest settings above 0.95 disable this additional path.
     * Keep the original wake audio and require the normal checked pipeline.
     */
    fun recoverOverlap(
        event: WakeWordDetection, threshold: Float, raw: WakeLevels, clean: WakeLevels,
    ): WakeWordDetection? {
        val primary = event.overlapScore ?: return null
        if (event.wakeWordId != "hey_jarvis" || event.detected || event.score !in 0f..1f ||
            threshold !in 0f..0.95f || primary !in maxOf(0.60f, threshold - 0.20f)..1f ||
            (threshold > 0.85f && (!event.strongOverlap || primary < 0.75f)) ||
            primary >= threshold || event.score >= threshold) return null
        fun supported(x: WakeLevels, minimum: Float): Boolean {
            val floor = x.ambient ?: return false
            val voice = x.speech ?: return false
            return floor in -48f..0f && voice in minimum..0f && voice - floor >= 3.5f
        }
        if (!supported(raw, -35f) || !supported(clean, -32f)) return null
        return event.copy(score = maxOf(primary, event.score), verifyPair = true, verifyOverlap = true)
    }

    // Only the Portal hearing a strong foreground candidate may dip its
    // own music before the result. Group ducking remains winner-only.
    fun earlyDuck(event: WakeWordDetection, raw: WakeLevels, processed: WakeLevels): Boolean {
        if (event.wakeWordId != "hey_jarvis" || (!event.verifyPair && !event.verifyPlayback)) return false
        if (event.verifyPair && maskedVoice(raw, processed, event.score)) return true
        return event.score in 0.78f..1f && foreground(raw, processed) &&
            (processed.rise ?: MISSING_DB) >= 11f && (processed.speech ?: MISSING_DB) >= -32f
    }

    private const val MISSING_DB = -120f
}
