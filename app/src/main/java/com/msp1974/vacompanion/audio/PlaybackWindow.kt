package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt

/**
 * Two seconds of 16 kHz capture, summarized without retaining PCM.
 * One instance per producer. Time and audio never cross mute, player stop,
 * recorder switch or frame gaps. Only a completed window allocates a report.
 * A low input is an observation, never proof of a missed call.
 */
internal class PlaybackWindow {
    data class Report(
        val samples: Int,
        val rmsDbfs: Int?,
        val peak: Int,
        val longestZeroMs: Int,
        val maxScorePercent: Int?,
        val matchedFrames: Int,
    )

    private var samples = 0
    private var peak = 0
    private var energy = 0L
    private var zeroRun = 0
    private var longestZero = 0
    private var best = -1f
    private var matches = 0
    private var last = -1L
    private var source = 0

    fun reset() {
        samples = 0
        peak = 0
        energy = 0
        zeroRun = 0
        longestZero = 0
        best = -1f
        matches = 0
        last = -1
        source = 0
    }

    fun observe(
        frame: ShortArray,
        atMs: Long,
        enabled: Boolean,
        sourceId: Int = 0,
        primary: Float? = null,
        matched: Boolean = false,
    ): Report? {
        if (!enabled || frame.isEmpty() || frame.size > RATE) {
            reset()
            return null
        }
        if (last >= 0 && (atMs - last !in 0L..250L || source != sourceId)) reset()
        last = atMs
        source = sourceId
        for (s in frame) {
            val n = abs(s.toInt())
            peak = maxOf(peak, n)
            energy += n.toLong() * n
            zeroRun = if (n == 0) zeroRun + 1 else 0
            longestZero = maxOf(longestZero, zeroRun)
        }
        if (primary != null && primary in 0f..1f) best = maxOf(best, primary)
        if (matched) matches++
        samples += frame.size
        if (samples < RATE * 2) return null
        // Keep a short final chunk whole. The actual sample count is reported.
        val rms = if (peak == 0) null else
            (10 * log10(energy.toDouble() / samples / 32768.0 / 32768.0)).roundToInt()
        val result = Report(samples, rms, peak, longestZero * 1000 / RATE,
            if (best >= 0f) (100 * best).roundToInt() else null, matches)
        reset()
        return result
    }

    private companion object {
        const val RATE = VACAAudioFormat.SAMPLE_RATE_HZ
    }
}
