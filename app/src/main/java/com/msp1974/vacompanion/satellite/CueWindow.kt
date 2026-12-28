package com.msp1974.vacompanion.satellite

/**
 * Ten visual cues. Time is elapsed realtime, including sleep. No preference writes.
 * A device sleep, UI stall, stale proposal or skipped cue never buys more time.
 */
internal class CueWindow(private val start: Long) {
    private var visibleAt = start
    private var firstPaint = -1L
    private var issued = 0
    private var owner: CueMark? = null
    private var closed = false

    companion object {
        const val COUNT = 10
        const val FIRST = 15_000L
        const val PERIOD = 18_000L
        const val OPEN = 5_000L
        const val LIMIT = FIRST + (COUNT - 1) * PERIOD + OPEN
        const val LEASE = 750L
    }

    private fun slot(now: Long): Int {
        val delta = now - start - FIRST
        if (closed || now < start || delta < 0 || now - start >= LIMIT || delta % PERIOD >= OPEN) return 0
        return 1 + (delta / PERIOD).toInt()
    }

    // Positive = speak once, negative = seconds before next cue, zero = ended.
    @Synchronized fun display(now: Long): Int {
        if (closed || now < start || now - start >= LIMIT ||
            now - visibleAt !in 0L..LEASE) {
            stop()
            return 0
        }
        visibleAt = now
        val cue = slot(now)
        if (cue > 0) return cue
        firstPaint = -1L
        val left = if (now - start < FIRST) FIRST - (now - start)
                   else PERIOD - ((now - start - FIRST) % PERIOD)
        return -((left + 999) / 1000).toInt()
    }

    // A proposed cue is not eligible until the view has rendered it.
    @Synchronized fun painted(cue: Int, now: Long) {
        if (cue > 0 && slot(now) == cue && slot(visibleAt) == cue &&
            now - visibleAt in 0L..LEASE && firstPaint < 0L) firstPaint = now
    }

    @Synchronized fun claim(mark: CueMark, now: Long): Boolean {
        val cue = slot(now)
        if (firstPaint < 0 || mark.at < firstPaint || cue <= issued || cue != slot(mark.at) || cue != slot(visibleAt) ||
            now - visibleAt !in 0L..LEASE || now - mark.at !in 0L..240L ||
            mark.score !in 0.50f..1f) return false
        issued = cue
        owner = mark
        return true
    }

    @Synchronized fun current(mark: CueMark, now: Long): Boolean =
        !closed && owner === mark && slot(now) == issued && now >= mark.at && now - start < LIMIT &&
            now - visibleAt in 0L..LEASE && now - mark.at <= 1_000L

    @Synchronized fun stop() {
        closed = true
        owner = null
    }
}

// Preserve pre-rounding eligibility across the existing detection copies.
class CueMark internal constructor(internal val at: Long, internal val score: Float) {
    override fun toString() = "attended"
}

/** One capture writer. A backlog, skipped sample or repeated identity cannot backdate a cue. */
internal class CueClock {
    private class Stamp(frame: ShortArray, val at: Long) : java.lang.ref.WeakReference<ShortArray>(frame)
    private val slots = java.util.concurrent.atomic.AtomicReferenceArray<Stamp?>(16)
    private var next = 0

    fun offer(frame: ShortArray, at: Long) {
        slots.set(next, Stamp(frame, at))
        next = (next + 1) % slots.length()
    }

    fun readAt(frame: ShortArray): Long? {
        var at: Long? = null
        for (i in 0 until slots.length()) {
            val stamp = slots.get(i) ?: continue
            if (stamp.get() !== frame) continue
            if (at != null) return null
            at = stamp.at
        }
        return at
    }
}
