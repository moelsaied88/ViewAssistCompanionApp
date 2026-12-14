package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Limit extra gain before it clips. A complete capture frame is already in hand, so
 * this needs no extra buffering. Use a short lookahead inside the frame to avoid
 * abruptly changing level between syllables, and return slowly to the requested gain.
 * The raw room vote and the render reference never go through this stage.
 */
internal class PeakGuard {
    private var attenuation = 1f

    fun reset() { attenuation = 1f }

    fun apply(frame: ShortArray, gainDb: Float): ShortArray {
        if (gainDb <= 0f) {
            reset()
            return WebRtcMicProcessor.applyGainDb(frame, gainDb)
        }
        val requested = 10f.pow(gainDb / 20f)
        val result = ShortArray(frame.size)
        var offset = 0
        // Each 5 ms ramp targets the more restrictive peak of this block and the next.
        // A sudden peak in the first block takes priority over smoothing.
        var current = limit(frame, 0, requested)
        while (offset < frame.size) {
            val next = limit(frame, offset + BLOCK, requested)
            val start = min(attenuation, current)
            val end = min(min(current, next), start + RELEASE_STEP)
            val n = min(BLOCK, frame.size - offset)
            for (i in 0 until n) {
                val scale = start + (end - start) * (i + 1) / n
                result[offset + i] = (frame[offset + i] * requested * scale).roundToInt()
                    .coerceIn(-CEILING, CEILING).toShort()
            }
            attenuation = end
            current = next
            offset += n
        }
        return result
    }

    private fun limit(frame: ShortArray, start: Int, gain: Float): Float {
        var peak = 0
        for (i in start until min(start + BLOCK, frame.size)) {
            peak = maxOf(peak, abs(frame[i].toInt()))
        }
        return if (peak * gain > CEILING) CEILING / (peak * gain) else 1f
    }

    companion object {
        private const val BLOCK = VACAAudioFormat.SAMPLE_RATE_HZ / 200
        private const val CEILING = 31744
        private const val RELEASE_STEP = 0.02f
    }
}
