package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import kotlin.math.roundToInt

/** A reversible dip in spoken reply PCM. No effect on system volume, alarms,
 * music or announcements. The echo reference receives the exact same PCM.
 */
internal class ReplyOverlap(private val rate: Int, private val width: Int, private val channels: Int) {
    private var nextCheck = 0L
    private var restoreAt = 0L
    private var gain = 1f
    private var first = -1L
    private var armed = true

    // Recheck between writes even when a whole long utterance arrives in
    // one transport packet. Preserve interleaving and the existing AudioTrack.
    fun slices(input: ByteArray, write: (ByteArray) -> Boolean) {
        if (width != 2 || channels !in 1..2 || rate !in 8000..192000 || input.size % (2 * channels) != 0) {
            write(input)
            return
        }
        val size = (rate / 25) * channels * width
        if (input.size <= size) {
            write(input)
            return
        }
        var offset = 0
        while (offset < input.size) {
            val end = minOf(input.size, offset + size)
            if (!write(input.copyOfRange(offset, end))) break
            offset = end
        }
    }

    fun mix(input: ByteArray, now: Long, eligible: Boolean, early: Boolean = false, evidence: () -> Boolean): ByteArray {
        if (width != 2 || rate !in 8000..192000 || channels !in 1..2 || input.size % (channels * 2) != 0) return input
        if (!eligible) {
            gain = 1f
            restoreAt = 0L
            armed = false
            return input
        }
        if (first < 0L) first = now
        val earliest = if (early) 320L else 1100L
        if (now - first >= earliest && now >= nextCheck) {
            val strong = evidence()
            if (strong && armed) {
                restoreAt = now + 520L
                nextCheck = now + 1_800L
                armed = false
            } else {
                if (!strong) armed = true
                nextCheck = now + 80L
            }
        }
        val target = if (now < restoreAt) 0.46f else 1f
        if (target == 1f && gain == 1f) return input
        val out = input.copyOf()
        val step = 0.54f / (rate * if (target < 1f) 0.025f else 0.12f)
        for (frame in out.indices step (2 * channels)) {
            gain += (target - gain).coerceIn(-step, step)
            for (ch in 0 until channels) {
                val i = frame + 2 * ch
                val sample = (input[i].toInt() and 255) or (input[i + 1].toInt() shl 8)
                val value = (sample * gain).roundToInt()
                out[i] = value.toByte()
                out[i + 1] = (value shr 8).toByte()
            }
        }
        return out
    }

    companion object {
        // Only a fresh, fully qualified wake during a reply gets this path.
        // Silence, weak audio and a late echo keep the ordinary cooldown.
        fun earlyRepeat(age: Long, raw: WakeLevels, clean: WakeLevels): Boolean =
            age in 1100L..1999L && nearby(raw, clean) && (clean.rise ?: -120f) >= 15f

        fun nearby(raw: WakeLevels, clean: WakeLevels): Boolean =
            (raw.speech ?: -120f) >= -37f && (clean.speech ?: -120f) >= -31f &&
                (raw.rise ?: -120f) >= 6f && (clean.rise ?: -120f) >= 12f
    }
}
