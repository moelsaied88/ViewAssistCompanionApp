package com.msp1974.vacompanion.satellite

/**
 * Times one spoken reply, so the log shows where the wait before it goes: Home Assistant (from
 * the end of the user's speech to the reply's audio-start) or this device (from audio-start to
 * the first audio handed to the speaker). Also logs how the reply's audio arrived: all at once
 * (Home Assistant's text-to-speech made the whole reply first) or spread out as it was spoken.
 *
 * The receive side ([onAudioStart], [onChunkReceived], [onAudioStop]) is called from the
 * connection's reader and [onAudioWritten] from the playback side, so the values they share are
 * volatile.
 */
class ReplyTiming(private val clock: () -> Long = System::currentTimeMillis) {
    @Volatile private var speechEndedAt = 0L
    @Volatile private var audioStartAt = 0L
    @Volatile private var firstWriteLogged = false

    private var bytesPerSecond = 0
    private var firstChunkAt = 0L
    private var lastChunkAt = 0L
    private var bytes = 0L
    private var chunks = 0

    fun onSpeechEnded() {
        speechEndedAt = clock()
    }

    fun onAudioStart(rate: Int, width: Int, channels: Int) {
        bytesPerSecond = rate * width * channels
        firstChunkAt = 0L
        lastChunkAt = 0L
        bytes = 0L
        chunks = 0
        firstWriteLogged = false
        audioStartAt = clock()
    }

    fun onChunkReceived(size: Int) {
        val now = clock()
        if (chunks == 0) firstChunkAt = now
        lastChunkAt = now
        bytes += size
        chunks++
    }

    /** The log line for the first audio of the reply written to the speaker, or null after that. */
    fun onAudioWritten(): String? {
        if (firstWriteLogged || audioStartAt == 0L) return null
        firstWriteLogged = true
        val now = clock()
        val line = StringBuilder("Reply: first audio after ${now - audioStartAt} ms")
        if (speechEndedAt in 1..audioStartAt) {
            line.append(" (Home Assistant took ${audioStartAt - speechEndedAt} ms from the end of speech to the reply)")
        }
        return line.toString()
    }

    /** The log line for the end of the reply's audio, or null if none came. */
    fun onAudioStop(): String? {
        if (audioStartAt == 0L || chunks == 0 || bytesPerSecond <= 0) return null
        val audioMs = bytes * 1000 / bytesPerSecond
        val spreadMs = lastChunkAt - firstChunkAt
        // Faster than a third of real time is taken as made up front and sent in one go.
        val how = if (spreadMs * 3 < audioMs) "all at once" else "as it was spoken"
        return "Reply: received $audioMs ms of audio in $chunks chunks over $spreadMs ms ($how), " +
            "first chunk ${firstChunkAt - audioStartAt} ms after audio-start"
    }
}
