package com.msp1974.vacompanion.satellite

/**
 * Silent replies: while do not disturb is on, the assistant's reply to a request is shown as text
 * (the dashboard shows Home Assistant's reply text) and not spoken (setting
 * `silent_replies_in_dnd`). Pure, so it can be tested on its own.
 */
object SilentReply {
    /** Shortest and longest time given to read a silent reply before listening again. */
    const val MIN_READ_MS = 1_500L
    const val MAX_READ_MS = 5_000L

    /** Reading time per character of the reply. */
    const val READ_MS_PER_CHAR = 60L

    /**
     * Whether to play the reply's audio. Only a reply to a request ([answersARequest]: started by
     * the wake word or a follow-up) is ever silent. An announcement or other audio Home Assistant
     * sends on its own (a timer, an alarm, a doorbell) always plays: nobody is looking at the
     * screen for it.
     */
    fun shouldSpeak(dndOn: Boolean, silentRepliesInDnd: Boolean, answersARequest: Boolean): Boolean =
        !(dndOn && silentRepliesInDnd && answersARequest)

    /**
     * How long to wait after a silent reply before listening again, when Home Assistant asked to
     * keep the conversation going (the reply was a question): time to read [text], which nobody
     * heard. Scaled to its length, between [MIN_READ_MS] and [MAX_READ_MS].
     */
    fun readingMs(text: String?): Long =
        ((text?.trim()?.length ?: 0) * READ_MS_PER_CHAR).coerceIn(MIN_READ_MS, MAX_READ_MS)
}
