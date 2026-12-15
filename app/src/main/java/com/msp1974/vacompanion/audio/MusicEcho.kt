package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * One instance on the capture thread. Compare local playback with the output of
 * the existing cancellers BEFORE user gain. Only the speaker reference crosses
 * a block boundary (20 ms). No microphone samples are kept.
 *
 * Only a stable, strong delayed copy is subtracted. A rise in independent
 * sound is advisory evidence for the paired wake checker, never a wake.
 */
internal class MusicEcho {
    private val reference = ShortArray(BLOCK + MAX_LAG)
    private val levels = DoubleArray(36)
    private val ratios = DoubleArray(36)
    private var last = -1L
    private var route = 0
    private var blocks = 0
    private var delay = -1
    private var coefficient = 0.0
    private var rising = 0
    private var measured = 0
    private var reduced = 0
    private var peak = 0.0
    private var before = 0.0
    private var after = 0.0
    private var speechBlocks = 0

    @Volatile private var foregroundAt = -1L
    fun recentForeground(now: Long): Boolean {
        val at = foregroundAt
        return at >= 0 && now - at in 0L..720L
    }

    data class Report(val blocks: Int, val maxCorrelationPct: Int, val reducedBlocks: Int,
        val beforeDb: Int, val afterDb: Int, val foregroundBlocks: Int)

    @Synchronized
    fun reset() {
        if (last < 0) return
        foregroundAt = -1
        last = -1
        blocks = 0
        delay = -1
        coefficient = 0.0
        rising = 0
        reference.fill(0)
        clearStats()
    }

    private fun clearStats() {
        measured = 0
        reduced = 0
        peak = 0.0
        before = 0.0
        after = 0.0
        speechBlocks = 0
    }

    // 80 ms of post-AEC audio. Keep both wake models' input and pre-roll
    // unchanged. Only remove echo while actively listening for a command.
    @Synchronized
    fun filter(out: ShortArray, speaker: ShortArray, now: Long, source: Int, command: Boolean): Report? {
        if (out.size != BLOCK || speaker.size < BLOCK || now < 0 || speaker === out) {
            reset()
            return null
        }
        if (last >= 0 && (now - last !in 1L..180L || source != route)) reset()
        last = now
        route = source
        var ref = 0.0
        var energy = 0.0
        var clipped = false
        for (i in out.indices) {
            val x = speaker[i].toDouble()
            val y = out[i].toDouble()
            ref += x * x
            energy += y * y
            if (abs(y) >= 32440) clipped = true
        }
        if (ref < BLOCK * 1024.0 || energy < BLOCK * 4.0 || clipped) {
            reset()
            return null
        }
        reference.copyInto(reference, 0, BLOCK, BLOCK + MAX_LAG)
        speaker.copyInto(reference, MAX_LAG, 0, BLOCK)
        // Coarse search on one quarter of the samples, then verify on both
        // complete half-blocks. No extra audio buffering or inference thread.
        var best = 0
        var bestPower = 0.0
        for (lag in 0..MAX_LAG) {
            var dot = 0.0
            var power = 0.0
            var i = 0
            while (i < BLOCK) {
                val x = reference[MAX_LAG + i - lag].toDouble()
                dot += x * out[i]
                power += x * x
                i += 4
            }
            if (power > 0 && dot * dot > bestPower * power) {
                bestPower = dot * dot / power
                best = lag
            }
        }
        var dot = 0.0
        var power = 0.0
        var weak = false
        for (half in 0..1) {
            var rr = 0.0
            var yy = 0.0
            var xy = 0.0
            for (i in half * HALF until (half + 1) * HALF) {
                val x = reference[MAX_LAG + i - best].toDouble()
                val y = out[i].toDouble()
                rr += x * x
                yy += y * y
                xy += x * y
            }
            if (rr < HALF * 1024.0 || yy < HALF * 4.0 ||
                xy * xy < 0.49 * rr * yy || (half == 1 && dot * xy <= 0)) weak = true
            power += rr
            dot += xy
        }
        val correlation = abs(dot) / sqrt(power.coerceAtLeast(1.0) * energy)
        val gain = dot / power.coerceAtLeast(1.0)
        val strong = !weak && correlation >= 0.80 && abs(gain) in 0.001..4.0
        val stable = command && strong && delay == best && gain * coefficient > 0 &&
            abs(gain - coefficient) <= 0.35 * abs(coefficient)
        if (stable) {
            // Subtract at most half of the correlated component. Never increase
            // a sample's magnitude, invert its sign or introduce speaker audio
            // into a silent sample. Taper both boundaries over 5 ms.
            val remove = 0.5 * gain
            for (i in out.indices) {
                val y = out[i].toInt()
                val amount = remove * reference[MAX_LAG + i - best] * minOf(80, i, BLOCK - 1 - i) / 80
                if (amount * y > 0) out[i] = (y - amount.coerceIn(-abs(y) * 0.5, abs(y) * 0.5))
                    .roundToInt().toShort()
            }
            reduced++
        }
        delay = if (strong) best else -1
        coefficient = if (strong) gain else 0.0
        // Compare the unmodified output with the speaker at the same time.
        // Use the previous 0.8 s of playback ending 1.44 s before the current
        // frame. This keeps the phrase out of its own background estimate.
        val db = dbfs(energy / BLOCK)
        val ratio = db - dbfs(ref / BLOCK)
        var above = 0
        if (blocks >= 28 && correlation < 0.30 && db >= -42) {
            for (age in 19..28) {
                val index = (blocks - age) % levels.size
                if (db - levels[index] >= 9.0 && ratio - ratios[index] >= 7.0) above++
            }
        }
        rising = if (above >= 7) rising + 1 else 0
        if (rising >= 2) {
            foregroundAt = now
            speechBlocks++
        }
        if (command || correlation >= 0.55) {
            rising = 0
            foregroundAt = -1
        }
        levels[blocks % levels.size] = db
        ratios[blocks % ratios.size] = ratio
        blocks++
        peak = maxOf(peak, correlation)
        before += energy
        if (stable) {
            for (v in out) after += v.toDouble() * v
        } else after += energy
        if (++measured < 25) return null
        val report = Report(measured, (100 * peak).roundToInt(), reduced,
            dbfs(before / measured / BLOCK).roundToInt(), dbfs(after / measured / BLOCK).roundToInt(), speechBlocks)
        clearStats()
        return report
    }

    private fun dbfs(power: Double) = 10 * log10(power / (32768.0 * 32768.0))

    private companion object {
        const val BLOCK = 1280
        const val HALF = BLOCK / 2
        const val MAX_LAG = 320
    }
}
