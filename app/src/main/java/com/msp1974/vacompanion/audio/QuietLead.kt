package com.msp1974.vacompanion.audio

/** Trim only the quiet prefix. Never drop audio inside a phrase or its trailing command.
 * Operates on already buffered 16 kHz mono samples, with no model latency or extra capture.
 */
internal object QuietLead {
    private const val MS = VACAAudioFormat.SAMPLE_RATE_HZ / 1000
    private const val MIN_KEEP = 1360 * MS
    private const val PAD = 160 * MS
    private const val FRAME = 10 * MS
    private const val STEP = 80 * MS
    private const val MAX_DROP = 640 * MS

    fun drop(frames: Iterable<ShortArray>, total: Int): Int {
        if (total <= MIN_KEEP) return 0
        var n = 0
        var power = 0L
        var peak = 0
        for (frame in frames) for (v in frame) {
            val a = kotlin.math.abs(v.toInt())
            peak = maxOf(peak, a)
            power += a.toLong() * a
            n++
            if (n % FRAME == 0) {
                // A transient or a soft consonant stops trimming, even if brief.
                if (peak > 100 || power > 30L * 30 * FRAME) {
                    val safe = minOf(n - FRAME - PAD, total - MIN_KEEP, MAX_DROP)
                    return safe.coerceAtLeast(0) / STEP * STEP
                }
                power = 0
                peak = 0
            }
        }
        // No acoustic evidence at all. Leave verification completely unchanged.
        return 0
    }
}
