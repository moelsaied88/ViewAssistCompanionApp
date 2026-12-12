package com.msp1974.vacompanion.audio

import android.media.AudioRecord
import android.media.AudioTimestamp

/**
 * When the last sample of each microphone read was recorded, on the [System.nanoTime] clock, so
 * the echo reference can be matched to the capture by time rather than by when the read
 * returned. Taken from AudioRecord's timestamp (a frame position paired with the moment it was
 * captured), extrapolated to the frames read so far. Without one (before API 24's timestamp is
 * ready, or on devices that don't give it) it is the moment the read returned.
 *
 * One thread: the microphone's.
 */
class CaptureClock {
    private val timestamp = AudioTimestamp()
    private var record: AudioRecord? = null
    private var framesRead = 0L
    private var stampFrames = 0L
    private var stampNanos = 0L
    private var stampAt = Long.MIN_VALUE
    private var haveStamp = false

    /** Notes [frames] frames just read from [record] and returns when the last was recorded. */
    fun endOfRead(record: AudioRecord, frames: Int, sampleRate: Int): Long {
        val now = System.nanoTime()
        if (record !== this.record) {
            this.record = record
            framesRead = 0
            haveStamp = false
            stampAt = Long.MIN_VALUE
        }
        framesRead += frames
        if (sampleRate <= 0) return now
        if (!haveStamp || now - stampAt >= REFRESH_NANOS) {
            stampAt = now
            haveStamp = runCatching {
                record.getTimestamp(timestamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
            }.getOrDefault(false) && timestamp.nanoTime > 0
            if (haveStamp) {
                stampFrames = timestamp.framePosition
                stampNanos = timestamp.nanoTime
            }
        }
        if (!haveStamp) return now
        val end = stampNanos + (framesRead - stampFrames) * 1_000_000_000L / sampleRate
        // Implausible (a stale stamp, a position that restarted): the read's own time.
        if (end > now + SLACK_NANOS || end < now - MAX_AGE_NANOS) {
            haveStamp = false
            return now
        }
        return end
    }

    companion object {
        private const val REFRESH_NANOS = 1_000_000_000L
        private const val SLACK_NANOS = 5_000_000L
        private const val MAX_AGE_NANOS = 500_000_000L
    }
}
