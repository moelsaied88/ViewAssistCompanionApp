package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.CallerWake
import kotlin.math.abs
import kotlin.math.ln
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow

/** Winning spoken streams only. Use advertised pre-roll or a private reference
 * strictly before the fast handoff. Inspect only after forwarding each frame. */
internal fun Flow<ShortArray>.observeCaller(
    wakeMs: Int, rate: Int, callerWake: CallerWake? = null,
    enabled: () -> Boolean, report: (String) -> Unit
): Flow<ShortArray> = flow {
    var meter: CallerShadow? = null
    fun current() = meter ?: CallerShadow(wakeMs, rate).also { meter = it }

    try {
        this@observeCaller.collect { frame ->
            emit(frame)
            try {
                if (enabled()) {
                    if (meter == null && wakeMs == 0 && rate == 16000) {
                        callerWake?.take(frame)?.let { wake ->
                            try {
                                meter = CallerShadow(800, rate)
                                current().add(wake)
                            } finally {
                                wake.fill(0)
                            }
                        }
                    }
                    current().add(frame)
                } else current().drop()
            } catch (_: Exception) {
                current().drop()
            }
        }
    } finally {
        callerWake?.invalidate()
        val counts = current().finish()
        runCatching { if (enabled()) report(counts) }
    }
}

private const val BLOCK = 640 // 40 ms mono 16 kHz
private const val WINDOW = 20
private const val LIMIT = 24

/** Fundamental frequency and two short-lag spectral envelope proxies.
 * Coarse acoustic continuity only. Similar voices and overlapping speech
 * can fool this test, and changing intonation can look like a shift. */
private data class Sound(val pitch: Double, val one: Double, val four: Double)

private fun voiced(x: ShortArray): Sound? {
    val mean = x.sum().toDouble() / BLOCK
    if (x.any { abs(it.toInt()) >= 32760 }) return null
    var power = 0.0
    for (sample in x) power += (sample - mean) * (sample - mean)
    if (power < BLOCK * 160.0 * 160) return null

    fun similarity(lag: Int): Double {
        var both = 0.0
        var energy = 0.0
        // Sample every fourth pair for pitch, retaining original lag units.
        for (i in lag until BLOCK step 4) {
            val a = x[i] - mean
            val b = x[i - lag] - mean
            both += a * b
            energy += a * a + b * b
        }
        return if (energy > 0) 2 * both / energy else 0.0
    }
    var best = 0.0
    var period = 0
    for (lag in 48..200 step 2) {
        val score = similarity(lag)
        if (score > best + 0.025) {
            period = lag
            best = score
        }
    }
    if (best < 0.70) return null
    return Sound(ln(16000.0 / period), similarity(1), similarity(4))
}

private fun summarize(blocks: List<Sound?>): Sound? {
    val sounds = blocks.filterNotNull()
    if (sounds.size < 8) return null
    fun median(fn: (Sound) -> Double) = sounds.map(fn).sorted()[sounds.size / 2]
    val pitch = median { it.pitch }
    // Reject steady tones and unstable mixtures as wake references or probes.
    val pitches = sounds.map { it.pitch }.sorted()
    if (pitches[3 * pitches.size / 4] - pitches[pitches.size / 4] > 0.30) return null
    val spread = median { abs(it.pitch - pitch) }
    if (spread !in 0.01..0.20) return null
    return Sound(pitch, median { it.one }, median { it.four })
}

private class CallerShadow(wakeMs: Int, rate: Int) {
    private val block = ShortArray(BLOCK)
    private val blocks = ArrayList<Sound?>(WINDOW)
    private var offset = 0
    private var skip = (wakeMs - 800).coerceAtLeast(0) * 16
    private var reference: Sound? = null
    private var state = when {
        rate != 16000 || wakeMs !in 1..2000 -> "unavailable"
        wakeMs < 800 -> "short"
        else -> "incomplete"
    }
    private var active = state == "incomplete"
    private var similar = 0
    private var shifted = 0
    private var uncertain = 0
    private var weak = 0

    fun add(frame: ShortArray) {
        if (!active) return
        var start = minOf(skip, frame.size)
        skip -= start
        while (active && start < frame.size) {
            val n = minOf(frame.size - start, BLOCK - offset)
            frame.copyInto(block, offset, start, start + n)
            offset += n
            start += n
            if (offset == BLOCK) {
                offset = 0
                blocks.add(voiced(block))
                block.fill(0)
                if (blocks.size == WINDOW) {
                    compare()
                    val tail = minOf(skip, frame.size - start)
                    skip -= tail
                    start += tail
                }
            }
        }
    }

    private fun compare() {
        val probe = summarize(blocks)
        val wake = reference
        if (wake == null) {
            blocks.clear()
            if (probe == null) {
                state = "weak"
                clear()
            } else {
                state = "usable"
                reference = probe
                skip = 4800 // HA verifier can use 300 ms after detection
            }
            return
        }
        if (probe == null) weak++ else {
            val pitch = abs(probe.pitch - wake.pitch)
            val shape = abs(probe.one - wake.one) + abs(probe.four - wake.four)
            when {
                pitch < 0.18 && shape < 0.22 -> similar++
                pitch > 0.30 && shape > 0.10 -> shifted++
                else -> uncertain++
            }
        }
        blocks.subList(0, WINDOW / 2).clear()
        if (weak + similar + shifted + uncertain >= LIMIT) clear()
    }

    private fun clear() {
        active = false
        block.fill(0)
        blocks.clear()
        reference = null
    }

    fun drop() {
        if (!active) return
        state = "dropped"
        clear()
    }

    fun finish(): String {
        clear()
        return "wake=$state similar=$similar shifted=$shifted uncertain=$uncertain weak=$weak"
    }
}
