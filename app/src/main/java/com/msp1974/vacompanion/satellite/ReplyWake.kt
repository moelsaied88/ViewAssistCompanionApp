package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.audio.ReplyEvidence.Kind
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection

/** Reply-specific checks. A dip cannot interrupt, and an uncertain reference
 * leaves the ordinary direct wake path alone. */
internal object ReplyWake {
    fun rejectEcho(kind: Kind, event: WakeWordDetection): Boolean =
        kind == Kind.SELF && event.wakeWordId == "hey_jarvis"

    fun recover(
        event: WakeWordDetection, kind: Kind, threshold: Float, margin: Float?,
        raw: WakeLevels, clean: WakeLevels, clipped: Float?, ageMs: Long, turnId: Long,
    ): WakeWordDetection? {
        if (kind != Kind.INDEPENDENT || margin != 0f || threshold !in 0.70f..0.90f ||
            event.wakeWordId != "hey_jarvis" || event.detected || ageMs !in 0L..240L ||
            event.score !in 0f..1f || event.score >= threshold ||
            (clipped ?: return null) !in 0f..0.005f) return null
        // The companion contributes a confidence check, never its much higher
        // score to the room vote. Both alternatives use recent LiveKit scores.
        val strict = event.companionScore?.takeIf { it in 0.42f..1f }
        val repeated = event.adaptiveScore?.takeIf { it in 0.55f..1f }
        val primary = maxOf(strict ?: 0f, repeated ?: 0f)
        if (primary == 0f || primary >= threshold ||
            (raw.speech ?: return null) !in -38f..0f || (clean.speech ?: return null) !in -32f..0f ||
            (raw.ambient ?: return null) !in -90f..0f || (clean.ambient ?: return null) !in -95f..0f ||
            (raw.rise ?: return null) < 4f || (clean.rise ?: return null) < 10f) return null
        return event.copy(score = maxOf(primary, event.score), verifyPair = true,
            verifyOverlap = true, replyTurn = turnId)
    }
}
