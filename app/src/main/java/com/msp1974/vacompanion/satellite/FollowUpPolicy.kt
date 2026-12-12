package com.msp1974.vacompanion.satellite

/**
 * When the follow-up window opens after a reply: listening for a few seconds without the wake word
 * (setting `follow_up_seconds`). Pure, so it can be tested on its own.
 */
object FollowUpPolicy {
    /** At most this many follow-ups in a row without the wake word. */
    const val MAX_FOLLOW_UPS = 3

    /** A reply shorter than this is treated as empty. */
    const val MIN_REPLY_MS = 300L

    /** A reply whose loudest sample stays under this (of 32767) is treated as silent. */
    const val SILENT_PEAK = 64

    /**
     * Whether the pipeline's reply was a spoken answer to the user's request that played to the
     * end: [answersARequest] (started by the wake word or a follow-up, not an announcement or other
     * audio Home Assistant sent on its own), not stopped early (wave, wake word, stop word), and
     * neither empty nor silent.
     */
    fun replyQualifies(
        answersARequest: Boolean,
        playedToEnd: Boolean,
        stoppedEarly: Boolean,
        replyMs: Long,
        replyPeak: Int,
        replyText: String?,
    ): Boolean {
        if (!answersARequest || !playedToEnd || stoppedEarly) return false
        if (replyMs < MIN_REPLY_MS || replyPeak < SILENT_PEAK) return false
        // No text at all means Home Assistant didn't say; an empty text is an empty reply.
        if (replyText != null && replyText.isBlank()) return false
        return true
    }

    /**
     * Whether to open the window: the setting is on ([windowSeconds] over 0), fewer than
     * [MAX_FOLLOW_UPS] follow-ups have been made since the wake word, and the reply qualifies.
     */
    fun shouldOpen(windowSeconds: Int, followUpsSoFar: Int, replyQualifies: Boolean): Boolean =
        windowSeconds > 0 && followUpsSoFar < MAX_FOLLOW_UPS && replyQualifies

    /** The loudest sample in 16-bit little-endian PCM [bytes], as a positive number. */
    fun peak16(bytes: ByteArray): Int {
        var peak = 0
        var i = 0
        while (i + 1 < bytes.size) {
            val s = ((bytes[i + 1].toInt() shl 8) or (bytes[i].toInt() and 0xFF)).toShort().toInt()
            val a = if (s < 0) -s else s
            if (a > peak) peak = a
            i += 2
        }
        return peak
    }
}
