package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels

/** Visual feedback is provisional. It never opens a stream or overrides a vote. */
object WakePreview {
    const val OWNER: Long = Long.MIN_VALUE

    fun show(
        spoken: Boolean, muted: Boolean, verifiedLocally: Boolean, playing: Boolean,
        raw: WakeLevels, processed: WakeLevels,
    ): Boolean =
        spoken && !muted && verifiedLocally &&
            (raw.speech ?: -120f) >= -35f && raw.foreground(false) &&
            (!playing || PlaybackWake.foreground(raw, processed))

    // During our own playback a nearby speaker competes with the raw speaker
    // level. Restore at most 2 dB of the steady-noise penalty only when speech
    // is independently strong after cancellation. Never exceed the raw vote.
    fun vote(raw: WakeLevels, processed: WakeLevels, playing: Boolean): Float? {
        val normal = raw.voteDbfs(playing) ?: return null
        if (!playing || !PlaybackWake.foreground(raw, processed)) return normal
        return minOf(raw.speech ?: normal, normal + 2f)
    }

    // Communicate only a coarse relative lift. The quieter of the raw and
    // post-canceller measurements prevents the loudspeaker alone from winning.
    fun clarity(raw: WakeLevels, processed: WakeLevels): Int? {
        val a = raw.rise ?: return null
        val b = processed.rise ?: return null
        if (!a.isFinite() || !b.isFinite()) return null
        return minOf(a, b).coerceIn(0f, 24f).toInt()
    }

    // In a busy room a strong score alone cannot grant the local shortcut.
    // Require server verification, preserving the full detection path.
    fun backgroundRisk(raw: WakeLevels, clean: WakeLevels): Boolean {
        val rawRise = raw.rise ?: return false
        val cleanRise = clean.rise ?: return false
        val busy = (raw.ambient ?: -120f) >= -43f || (clean.ambient ?: -120f) >= -43f
        return busy && (rawRise < 8f || cleanRise < 7f)
    }

    fun mayStream(won: Boolean, spoken: Boolean, muted: Boolean, connected: Boolean): Boolean =
        won && connected && (!spoken || !muted)
}
