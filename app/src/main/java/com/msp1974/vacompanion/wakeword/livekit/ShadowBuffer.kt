package com.msp1974.vacompanion.wakeword.livekit

import java.util.concurrent.atomic.AtomicReference

/** One producer and one consumer. No lock, wait, or inference in the producer. */
internal class ShadowBuffer {
    private val blocks = Array(3) { ShortArray(1280) }
    private val times = LongArray(3)
    private val gates = FloatArray(3)
    private val playback = BooleanArray(3)
    var playing = false
        private set
    var cutoff = 0f
        private set
    private var used = 0
    private var last = -1L
    @Volatile private var written = 0
    @Volatile private var taken = 0
    @Volatile private var copying = false
    private val reason = AtomicReference<String?>(null)
    val stopped get() = reason.get()
    fun stop(why: String) { reason.compareAndSet(null, why) }

    fun offer(frame: ShortArray, now: Long, gate: Float = .64f, local: Boolean = false) {
        copying = true
        try {
            if (stopped != null) return
            if (gate !in .01f..1f) return stop("gate")
            if (frame.isEmpty() || frame.size > 2560) return stop("input")
            if (last >= 0 && now - last !in 0..200L) return stop("gap")
            last = now
            var start = 0
            while (start < frame.size) {
                if (written - taken >= blocks.size) return stop("full")
                val i = written % blocks.size
                if (used == 0) {
                    gates[i] = gate
                    playback[i] = local
                }
                if (gates[i] != gate || playback[i] != local) return stop("mixed")
                val n = minOf(1280 - used, frame.size - start)
                frame.copyInto(blocks[i], used, start, start + n)
                start += n
                used += n
                if (used == 1280) {
                    times[i] = now
                    used = 0
                    written++
                }
            }
        } finally {
            copying = false
        }
    }

    fun take(dst: ShortArray, clock: () -> Long): Boolean {
        if (taken == written || stopped != null) return false
        val i = taken % blocks.size
        if (clock() - times[i] !in 0..120L) {
            stop("stale")
            return false
        }
        cutoff = gates[i]
        playing = playback[i]
        blocks[i].copyInto(dst)
        blocks[i].fill(0)
        taken++
        return true
    }

    // Worker only. Once stopped, subsequent offers cannot write.
    fun destroy() {
        stop("closed")
        while (copying) Thread.yield()
        blocks.forEach { it.fill(0) }
        times.fill(0L)
        playback.fill(false)
    }
}

/** Emit a versioned presence mask per 5.04 s of received samples, never samples or scores.
 * Bits: LiveKit 1/2, openWakeWord 4/16, Micro 8, simultaneous Open 32.
 * Bit 64 selects Open first with offset rescue only during local playback.
 * A partial bin, mixed threshold or playback or lost coverage must never count as a negative.
 */
internal class ShadowBins {
    private var mask = 0
    private var peak = 0L
    private var gate = 0f
    private var local = false
    private var count = 0
    private var mixed = false
    private var slow = 0
    var steps = 0
        private set

    fun step(scores: FloatArray, cutoff: Float, cost: Long, playing: Boolean = false): String? {
        require(scores.size == 5 && scores.all { it in 0f..1f } && cutoff in 0.01f..1f)
        require(cost >= 0)
        steps++
        if (cost > 35L) slow++
        if (cost > 75L || slow >= 3) return "overrun"
        if (steps <= 25) return null
        if (count == 0) {
            gate = cutoff
            local = playing
        } else if (gate != cutoff || local != playing) mixed = true
        if (scores[0] >= cutoff) mask = mask or 1
        if (scores[1] >= cutoff) mask = mask or 2
        if (scores[2] >= 0.50f) mask = mask or 4
        if (scores[3] > 0.97f) mask = mask or 8
        if (scores[4] >= 0.50f) mask = mask or 16
        if (scores[2] >= 0.50f && scores[4] >= 0.50f) mask = mask or 32
        // Only this aggregate sees the proposed decision. Never OR into the live path.
        if (scores[2] >= 0.50f || (playing && scores[4] >= 0.50f)) mask = mask or 64
        peak = maxOf(peak, cost)
        if (++count != 63) return null
        val report = if (mixed) "mixed" else "bits=$mask gate=${Math.round(gate * 100)}"
        count = 0
        mask = 0
        mixed = false
        val line = "v=2 steps=$steps $report maxMs=$peak"
        peak = 0
        return line
    }
}
