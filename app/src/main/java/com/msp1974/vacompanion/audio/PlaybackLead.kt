package com.msp1974.vacompanion.audio

import android.media.AudioTimestamp
import android.media.AudioTrack

/**
 * How long from now until the next frame written to an AudioTrack is heard, for
 * [EchoReference.Source.push]'s `aheadNanos`.
 *
 * Worked out from the track's timestamp (a frame position paired with the moment it left the
 * speaker, on the [System.nanoTime] clock) and the number of frames written so far. The timestamp
 * is asked for at most every [REFRESH_NANOS] and extrapolated in between. Before the track gives
 * one (it takes a moment after playback starts), its play head is used instead, which leaves out
 * the output latency; the echo canceller's own delay estimate covers that.
 *
 * Not thread-safe: use one per writing thread.
 */
class PlaybackLead {
    private val timestamp = AudioTimestamp()
    private var track: AudioTrack? = null
    private var stampFrames = 0L
    private var stampNanos = 0L
    private var stampAt = Long.MIN_VALUE
    private var haveStamp = false

    /**
     * How long, in nanoseconds, until frame [framesWritten] (counted from the track's start or its
     * last flush) is heard on [track] playing at [sampleRate], or null if it can't be told.
     */
    fun aheadNanos(track: AudioTrack, framesWritten: Long, sampleRate: Int): Long? {
        if (sampleRate <= 0) return null
        val now = System.nanoTime()
        if (track !== this.track) {
            this.track = track
            haveStamp = false
            stampAt = Long.MIN_VALUE
        }
        if (!haveStamp || now - stampAt >= REFRESH_NANOS) {
            stampAt = now
            haveStamp = runCatching { track.getTimestamp(timestamp) }.getOrDefault(false) &&
                timestamp.nanoTime > 0
            if (haveStamp) {
                stampFrames = timestamp.framePosition
                stampNanos = timestamp.nanoTime
            }
        }
        val presentedNow = if (haveStamp) {
            stampFrames + (now - stampNanos) * sampleRate / 1_000_000_000L
        } else {
            val head = runCatching { track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL }.getOrNull() ?: return null
            head
        }
        val queued = framesWritten - presentedNow
        // A stale timestamp (a flush the caller didn't tell us about) can put it behind.
        if (queued < 0) {
            haveStamp = false
            return 0L
        }
        return queued * 1_000_000_000L / sampleRate
    }

    /** Forgets the timestamp, for when the track is flushed and its frame count starts again. */
    fun reset() {
        track = null
        haveStamp = false
    }

    companion object {
        private const val REFRESH_NANOS = 100_000_000L
    }
}
