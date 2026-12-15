package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Match the post-AEC mic against the scheduled "voice" source only. The
 * reference includes its actual playback gain and any reply dip. Neither
 * wake model is delayed or fed different audio. No mic history is retained.
 */
internal class ReplyEvidence {
    enum class Kind { UNKNOWN, SELF, INDEPENDENT }
    private var turn: Long? = null
    private var source = 0
    private var last = -1L
    private var echoBlocks = 0
    private var localBlocks = 0
    private var echoAt = -1L
    private var localAt = -1L
    private var mixedAt = -1L
    private var mixedBlockAt = -1L
    private var first = -1L

    @Synchronized fun reset() {
        turn = null
        last = -1
        first = -1
        echoBlocks = 0
        localBlocks = 0
        echoAt = -1
        localAt = -1
        mixedAt = -1
        mixedBlockAt = -1L
    }

    @Synchronized fun state(id: Long, now: Long): Kind {
        if (turn != id || last < 0 || now - last !in 0L..200L) return Kind.UNKNOWN
        return when {
            // The classifier can finish after the speaker dominates again.
            // Mixed audio preserves direct detections without promoting weak ones.
            echoAt >= 0 && now - echoAt in 0L..480L ->
                if (mixedAt >= 0 && now - mixedAt in 0L..800L) Kind.UNKNOWN else Kind.SELF
            localAt >= 0 && now - localAt in 0L..560L -> Kind.INDEPENDENT
            else -> Kind.UNKNOWN
        }
    }

    // One writer (capture thread). Never hold a lock during the delay search.
    fun observe(id: Long, route: Int, now: Long, clean: ShortArray, voice: ShortArray) {
        if (clean.size != BLOCK || voice.size != WINDOW || now < 0) {
            reset()
            return
        }
        var energy = 0.0
        var clipped = 0
        for (s in clean) {
            energy += s.toDouble() * s
            if (abs(s.toInt()) >= 32440) clipped++
        }
        // Ignore an empty reference, gated blocks, and too little signal to
        // estimate a delay. Low energy must not manufacture a nearby speaker.
        val corr = if (energy < BLOCK * 16.0 || clipped > 6) null else match(clean, voice, energy)
        synchronized(this) {
            if (turn != id || source != route || now - last !in 1L..180L) {
                reset()
                first = now
            }
            turn = id
            source = route
            last = now
            if (corr == null) {
                mixedBlockAt = -1L
                localBlocks = 0
                echoBlocks = 0
                localAt = -1
                // Retain strong echo evidence for a short trailing silence.
                return
            }
            // A strong syllable of the reply can mask one 80 ms frame of
            // the caller. Two mixed blocks in three protect a direct wake.
            if (corr < 0.58 && energy >= BLOCK * 65536.0) {
                if (mixedBlockAt >= 0 && now - mixedBlockAt <= 180L) mixedAt = now
                mixedBlockAt = now
            }
            echoBlocks = if (corr >= 0.69) echoBlocks + 1 else 0
            localBlocks = if (corr <= 0.26 && energy >= BLOCK * 65536.0) localBlocks + 1 else 0
            if (corr >= 0.87 || echoBlocks >= 2) {
                echoAt = now
                localAt = -1
            } else if (localBlocks >= 2 && now - first >= 160L) {
                localAt = now
                echoAt = -1
            }
        }
    }

    private fun match(mic: ShortArray, ref: ShortArray, energy: Double): Double? {
        // Account for speaker latency, room path, neural processing delay
        // and capture timestamp jitter. Find a peak cheaply, then verify it
        // with every sample, including inverted echo paths.
        var best = -1
        var score = 0.0
        for (start in 0..(WINDOW - BLOCK)) {
            var dot = 0.0
            var power = 0.0
            var i = 0
            while (i < BLOCK) {
                val x = ref[start + i].toDouble()
                power += x * x
                dot += x * mic[i]
                i += 8
            }
            if (power >= BLOCK / 8 * 1024.0 && dot * dot > score * power) {
                best = start
                score = dot * dot / power
            }
        }
        if (best < 0) return null
        var peak = 0.0
        for (start in maxOf(0, best - 2)..minOf(WINDOW - BLOCK, best + 2)) {
            var dot = 0.0
            var power = 0.0
            for (i in mic.indices) {
                val x = ref[start + i].toDouble()
                dot += x * mic[i]
                power += x * x
            }
            if (power >= BLOCK * 1024.0) peak = maxOf(peak, abs(dot) / sqrt(power * energy))
        }
        return peak
    }

    companion object {
        const val BLOCK = 1280
        const val WINDOW = 4480 // 80 ms mic, searches 180 ms behind to 20 ms ahead
    }
}
