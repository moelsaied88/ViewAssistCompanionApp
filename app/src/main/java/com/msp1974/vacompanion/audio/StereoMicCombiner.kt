package com.msp1974.vacompanion.audio

import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * "Use both microphones": turns the two channels of the built-in microphone pair into the one mono
 * stream the rest of the microphone path expects (WebRTC, gain, wake word, speech to text), at the
 * same rate and with the same number of samples per read, so nothing downstream changes.
 *
 * Deliberately simple, not a beamformer:
 *  - Delay and sum: the small delay between the two microphones (sound reaches one a few samples
 *    before the other) is measured by cross-correlation while someone is speaking, and the earlier
 *    channel is delayed by it, so the two add up in step instead of colouring the sound. The delay
 *    moves by at most one sample at a time, and only once the same new value has been seen on
 *    [LAG_CONFIRM_FRAMES] frames in a row.
 *  - Best-channel weighting: each channel is weighted by how far it is above its own noise floor
 *    (its signal-to-noise ratio) over each 10 ms frame, smoothed, so the microphone that hears the
 *    speaker better counts for more and a dead or blocked one drops out. Weights only learn from
 *    frames with speech in them, and change smoothly within a frame.
 *
 * While this device is playing something that the echo canceller is taking out ([combine]'s
 * `hold`), the weights and the delay are held where they are: the louder microphone then is the
 * one nearest the speaker, and moving the mix while the echo canceller is adapting to it would
 * only make its job harder.
 *
 * Not thread-safe: one instance per AudioRecord, used from the capture thread only.
 */
class StereoMicCombiner(private val maxLag: Int = MAX_LAG_SAMPLES) {

    // The last [maxLag] samples of each channel, so a delayed channel can reach into the previous read.
    private val history0 = ShortArray(maxLag)
    private val history1 = ShortArray(maxLag)

    // Scratch: each channel with its history in front, reused between frames.
    private var ext0 = ShortArray(maxLag + FRAME_SAMPLES)
    private var ext1 = ShortArray(maxLag + FRAME_SAMPLES)

    /** Weight of channel 0 (channel 1 gets the rest), 0..1. */
    var weight0 = 0.5f
        private set

    /** Samples channel 1 hears the sound after channel 0 (negative: before it). */
    var lag = 0
        private set

    private var pendingLag = 0
    private var pendingCount = 0
    private var noise0 = -1.0
    private var noise1 = -1.0
    private var holdLeft = 0

    // Stats for the periodic report, see [takeStats].
    private var statFrames = 0
    private var statWeightSum = 0.0
    private var statIdentical = 0
    private var statHeld = 0

    /**
     * Combines [frames] interleaved stereo frames from [interleaved] (left, right, left, ...) into
     * [frames] mono samples. [hold] means this device is playing audio that the echo canceller is
     * taking out, so the mix is not to be moved.
     */
    fun combine(interleaved: ShortArray, frames: Int, hold: Boolean = false): ShortArray {
        val out = ShortArray(frames)
        var start = 0
        while (start < frames) {
            val len = minOf(FRAME_SAMPLES, frames - start)
            processFrame(interleaved, start, len, out, hold)
            start += len
        }
        return out
    }

    private fun processFrame(interleaved: ShortArray, start: Int, len: Int, out: ShortArray, hold: Boolean) {
        if (ext0.size < maxLag + len) {
            ext0 = ShortArray(maxLag + len)
            ext1 = ShortArray(maxLag + len)
        }
        history0.copyInto(ext0)
        history1.copyInto(ext1)
        var sum0 = 0.0
        var sum1 = 0.0
        var identical = true
        for (n in 0 until len) {
            val l = interleaved[2 * (start + n)]
            val r = interleaved[2 * (start + n) + 1]
            ext0[maxLag + n] = l
            ext1[maxLag + n] = r
            sum0 += l.toDouble() * l
            sum1 += r.toDouble() * r
            if (l != r) identical = false
        }
        val power0 = sum0 / len
        val power1 = sum1 / len

        noise0 = trackNoise(noise0, power0)
        noise1 = trackNoise(noise1, power1)
        val snr0 = power0 / noise0
        val snr1 = power1 / noise1

        if (hold) holdLeft = HOLD_FRAMES else if (holdLeft > 0) holdLeft--
        val held = holdLeft > 0
        val previousWeight = weight0
        if (!held) {
            val dead0 = power0 < DEAD_POWER
            val dead1 = power1 < DEAD_POWER
            val target = when {
                dead0 && !dead1 -> 0f
                dead1 && !dead0 -> 1f
                snr0 < SPEECH_SNR && snr1 < SPEECH_SNR -> null // nothing to learn from
                else -> (snr0 / (snr0 + snr1)).toFloat()
            }
            if (target != null) weight0 += WEIGHT_ALPHA * (target - weight0)
            if (snr0 >= SPEECH_SNR && snr1 >= SPEECH_SNR && !identical) updateLag(len, power0, power1)
        }

        // Delay the channel that hears the sound first, so both are in step.
        val d0 = maxOf(lag, 0)
        val d1 = maxOf(-lag, 0)
        for (n in 0 until len) {
            // Moves smoothly from the last frame's weight to this one's.
            val w = previousWeight + (weight0 - previousWeight) * (n + 1) / len
            val v = w * ext0[maxLag + n - d0] + (1f - w) * ext1[maxLag + n - d1]
            out[start + n] = v.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }

        // Keep the end of this frame for the next one.
        if (maxLag > 0) {
            ext0.copyInto(history0, 0, len, len + maxLag)
            ext1.copyInto(history1, 0, len, len + maxLag)
        }

        statFrames++
        statWeightSum += weight0
        if (identical) statIdentical++
        if (held) statHeld++
    }

    /**
     * Noise floor: follows the power straight down, and creeps up slowly, so it settles on the
     * quiet between words and isn't pulled up by speech.
     */
    private fun trackNoise(noise: Double, power: Double): Double {
        val next = when {
            noise < 0 -> power
            power < noise -> power
            else -> noise * NOISE_RISE
        }
        return maxOf(next, MIN_NOISE_POWER)
    }

    /** Finds the delay between the channels in this frame and moves [lag] towards it once it holds. */
    private fun updateLag(len: Int, power0: Double, power1: Double) {
        var best = lag
        var bestCorr = Double.NEGATIVE_INFINITY
        for (l in -maxLag..maxLag) {
            val a = maxLag - maxOf(l, 0)
            val b = maxLag - maxOf(-l, 0)
            var s = 0.0
            for (n in 0 until len) s += ext0[a + n].toDouble() * ext1[b + n]
            if (s > bestCorr) {
                bestCorr = s
                best = l
            }
        }
        val norm = sqrt(power0 * power1) * len
        if (norm <= 0.0 || bestCorr / norm < MIN_CORRELATION) return
        if (best == pendingLag) pendingCount++ else {
            pendingLag = best
            pendingCount = 1
        }
        if (pendingCount >= LAG_CONFIRM_FRAMES && pendingLag != lag) {
            lag += if (pendingLag > lag) 1 else -1
        }
    }

    /**
     * One line on how the two channels have been combined since the last call: the average weight
     * of each, the delay, and how many frames had both channels exactly the same (then the device
     * is giving the same microphone twice and combining changes nothing). Resets the counts.
     */
    fun takeStats(): String {
        val frames = statFrames.coerceAtLeast(1)
        val avg = statWeightSum / frames
        val text = "weights %.2f/%.2f, delay %+d samples, identical channels %d%%, held %d%%".format(
            avg, 1 - avg, lag, statIdentical * 100 / frames, statHeld * 100 / frames
        )
        statFrames = 0
        statWeightSum = 0.0
        statIdentical = 0
        statHeld = 0
        return text
    }

    companion object {
        /** 10 ms at 16 kHz: weights are worked out per frame of this size. */
        const val FRAME_SAMPLES = 160

        /** The largest delay looked for: 8 samples at 16 kHz is 0.5 ms, about 17 cm of travel. */
        const val MAX_LAG_SAMPLES = 8

        /** A channel this far over its noise floor (power ratio, +6 dB) counts as hearing speech. */
        const val SPEECH_SNR = 4.0

        /** How far each frame moves the weights towards their target (about 200 ms to settle). */
        const val WEIGHT_ALPHA = 0.05f

        /** Frames a new delay must be seen on in a row before the delay moves towards it. */
        const val LAG_CONFIRM_FRAMES = 3

        /** How alike the channels must be (normalised correlation) for a delay to be trusted. */
        const val MIN_CORRELATION = 0.5

        /** Frames the mix stays held after the echo canceller's reference goes quiet (300 ms). */
        const val HOLD_FRAMES = 30

        /** Under this power (RMS under 1) a channel is silent: a dead or disconnected microphone. */
        private const val DEAD_POWER = 1.0

        /** The noise floor is never taken as lower than this. */
        private const val MIN_NOISE_POWER = 1.0

        /** Per-frame rise of the noise floor, about +2 dB a second. */
        private const val NOISE_RISE = 1.005
    }
}
