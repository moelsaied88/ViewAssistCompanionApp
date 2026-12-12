package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class AecStatsTest {

    private val frame = AecStats.FRAME

    /** A frame of noise at [amplitude]. */
    private fun noise(random: Random, amplitude: Double) =
        ShortArray(frame) { (random.nextDouble(-1.0, 1.0) * amplitude).toInt().toShort() }

    @Test
    fun nothingToReportWithoutPlayback() {
        val stats = AecStats()
        val silence = ShortArray(frame)
        repeat(100) { stats.onFrame(silence, 0, silence, silence, 0) }
        assertNull(stats.report(null))
    }

    @Test
    fun findsTheDelayOfTheEchoFromTheLevels() {
        val stats = AecStats()
        val random = Random(4)
        val delayFrames = 12 // 120 ms
        // Playback whose level jumps about every few frames, heard 12 frames later, 20 dB down.
        val levels = DoubleArray(600) { if (random.nextBoolean()) 8000.0 else 800.0 }
        val refs = levels.map { noise(random, it) }
        for (t in levels.indices) {
            val echoLevel = if (t >= delayFrames) levels[t - delayFrames] / 10 else 0.0
            val mic = noise(random, echoLevel + 5)
            stats.onFrame(refs[t], 0, mic, mic, 0)
        }
        val (lag, corr) = stats.bestLag()
        assertEquals(delayFrames, lag)
        assertTrue("correlation $corr", corr > 0.5)
        val line = stats.report(doubleArrayOf(10.0, 6.5, 118.0, Double.NaN))!!
        assertTrue(line, line.contains("level-envelope delay 120 ms"))
        assertTrue(line, line.contains("ERLE 6.5 dB") && line.contains("delay 118 ms") && line.contains("likelihood n/a"))
    }

    @Test
    fun countsOutputSamplesAtFullScale() {
        val stats = AecStats()
        val random = Random(5)
        val ref = noise(random, 8000.0)
        stats.onFrame(ref, 0, ref, ref, 0)
        stats.onOutput(shortArrayOf(Short.MAX_VALUE, 0, Short.MIN_VALUE, 100))
        val line = stats.report(null)!!
        assertTrue(line, line.contains("output clipped 2 samples"))
        assertTrue(line, line.contains("unavailable"))
    }
}
