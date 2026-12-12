package com.msp1974.vacompanion.audio

import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Numbers for the periodic "AEC: ..." log line, to tell from a device log how well the echo
 * canceller is doing while this device plays something:
 *  - the levels of the reference (what is played), of the raw microphone and of the processed
 *    microphone, over the frames that had playback in their reference;
 *  - the delay between the reference and its echo in the microphone, estimated here from the two
 *    level envelopes (10 ms steps, 0 to [MAX_LAG_FRAMES] frames), with how well they correlate.
 *    AEC3 works this out itself; this one is to compare with the hint and with AEC3's own figure;
 *  - how many output samples (after the mic gain setting) hit full scale.
 * AEC3's own statistics (echo return loss, ERLE, its delay, residual echo likelihood) are added by
 * the caller when the native library can give them.
 *
 * Not thread-safe: called by [WebRtcMicProcessor] under its own lock.
 */
class AecStats {

    private var frames = 0
    private var playbackFrames = 0
    private var refPower = 0.0
    private var micPower = 0.0
    private var outPower = 0.0
    private var outputClipped = 0L

    // Envelope delay estimate: recent reference levels, deviations from slow running means, and
    // correlation sums per lag.
    private val refHistory = DoubleArray(MAX_LAG_FRAMES + 1)
    private val refAudibleHistory = BooleanArray(MAX_LAG_FRAMES + 1)
    private var historyPos = 0
    private var refMean = Double.NaN
    private var micMean = Double.NaN
    private val xy = DoubleArray(MAX_LAG_FRAMES + 1)
    private val rr = DoubleArray(MAX_LAG_FRAMES + 1)
    private var cc = 0.0
    private var correlated = 0

    /**
     * One 10 ms frame: [FRAME] samples of the reference at [refOffset], of the raw capture
     * ([raw], before processing) and of the processed capture ([out]), both at [offset].
     */
    fun onFrame(reference: ShortArray, refOffset: Int, raw: ShortArray, out: ShortArray, offset: Int) {
        frames++
        val ref = power(reference, refOffset)
        val mic = power(raw, offset)
        val audible = ref >= AUDIBLE_POWER
        if (audible) {
            playbackFrames++
            refPower += ref
            micPower += mic
            outPower += power(out, offset)
        }

        val refDb = db(ref)
        val micDb = db(mic)
        refMean = if (refMean.isNaN()) refDb else refMean + MEAN_ALPHA * (refDb - refMean)
        micMean = if (micMean.isNaN()) micDb else micMean + MEAN_ALPHA * (micDb - micMean)
        historyPos = (historyPos + 1) % refHistory.size
        refHistory[historyPos] = refDb - refMean
        refAudibleHistory[historyPos] = audible

        // Only while something has been playing within the lags looked at.
        if (refAudibleHistory.any { it }) {
            val c = micDb - micMean
            cc += c * c
            for (lag in 0..MAX_LAG_FRAMES) {
                val r = refHistory[Math.floorMod(historyPos - lag, refHistory.size)]
                xy[lag] += r * c
                rr[lag] += r * r
            }
            correlated++
        }
    }

    /** The final microphone output, after the mic gain setting, to count samples at full scale. */
    fun onOutput(samples: ShortArray) {
        for (s in samples) if (s >= Short.MAX_VALUE || s <= Short.MIN_VALUE) outputClipped++
    }

    /** Frames seen since the last report. */
    val framesSeen: Int get() = frames

    /**
     * The log line's text, or null if nothing played since the last report. [aec3] is AEC3's
     * {ERL dB, ERLE dB, delay ms, residual echo likelihood} (NaN where not reported), or null if
     * the native library can't give them. Resets for the next period.
     */
    fun report(aec3: DoubleArray?): String? {
        val text = if (playbackFrames == 0) null else buildString {
            val ref = db(refPower / playbackFrames)
            val mic = db(micPower / playbackFrames)
            val out = db(outPower / playbackFrames)
            append("$playbackFrames of $frames frames with playback; reference %.1f dBFS, mic %.1f dBFS (%+.1f dB), processed %.1f dBFS".format(ref, mic, mic - ref, out))
            val (lag, corr) = bestLag()
            if (lag != null) append("; level-envelope delay ${lag * 10} ms (correlation %.2f)".format(corr))
            if (aec3 != null && aec3.size >= 4) {
                append("; AEC3 ERL ${fmt(aec3[0], " dB")}, ERLE ${fmt(aec3[1], " dB")}, delay ${fmt(aec3[2], " ms", 0)}, residual echo likelihood ${fmt(aec3[3], "", 2)}")
            } else {
                append("; AEC3 statistics unavailable (native library needs a rebuild)")
            }
            append("; output clipped $outputClipped samples")
        }
        reset()
        return text
    }

    /** The lag with the highest correlation, and that correlation; null lag if too little data. */
    internal fun bestLag(): Pair<Int?, Double> {
        if (correlated < MIN_CORRELATED_FRAMES || cc <= 0.0) return null to 0.0
        var best: Int? = null
        var bestCorr = Double.NEGATIVE_INFINITY
        for (lag in 0..MAX_LAG_FRAMES) {
            if (rr[lag] <= 0.0) continue
            val corr = xy[lag] / sqrt(rr[lag] * cc)
            if (corr > bestCorr) {
                bestCorr = corr
                best = lag
            }
        }
        return best to bestCorr
    }

    private fun reset() {
        frames = 0
        playbackFrames = 0
        refPower = 0.0
        micPower = 0.0
        outPower = 0.0
        outputClipped = 0
        xy.fill(0.0)
        rr.fill(0.0)
        cc = 0.0
        correlated = 0
    }

    private fun fmt(v: Double, unit: String, decimals: Int = 1): String =
        if (v.isNaN()) "n/a" else "%.${decimals}f".format(v) + unit

    companion object {
        /** 10 ms at 16 kHz. */
        const val FRAME = 160

        /** The longest delay looked for, in 10 ms frames (600 ms). */
        const val MAX_LAG_FRAMES = 60

        /** Reference power counted as playing (about -80 dBFS). */
        private const val AUDIBLE_POWER = 10.0

        /** Running means for the envelopes, about 1 s. */
        private const val MEAN_ALPHA = 0.01

        /** Frames with playback needed before a delay is reported (2 s). */
        private const val MIN_CORRELATED_FRAMES = 200

        private fun power(samples: ShortArray, offset: Int): Double {
            var sum = 0.0
            for (n in offset until offset + FRAME) {
                val v = samples[n].toDouble()
                sum += v * v
            }
            return sum / FRAME
        }

        /** Power (in 16-bit units squared) in dBFS, floored at -100. */
        fun db(power: Double): Double =
            if (power <= 0.0) -100.0 else maxOf(-100.0, 10 * log10(power) - 20 * log10(32768.0))
    }
}
