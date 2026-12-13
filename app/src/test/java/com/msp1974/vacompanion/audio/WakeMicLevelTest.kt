package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WakeMicLevelTest {

    private val sampleRate = 16000

    /** One 80 ms frame of a square wave at [amplitude] (0..1 of full scale), so its RMS is exact. */
    private fun square(amplitude: Float): ShortArray {
        val peak = (amplitude * 32767f).toInt().toShort()
        return ShortArray(1280) { i -> if (i % 2 == 0) peak else (-peak).toShort() }
    }

    private fun MicLevelMonitor.feed(frames: Int, amplitude: Float) = repeat(frames) { update(square(amplitude), sampleRate) }

    // ---- clipping

    @Test
    fun noClippingBelowFullScale() {
        val m = MicLevelMonitor()
        m.feed(10, 0.5f)
        assertEquals(0f, m.clippedFraction(2000)!!, 0f)
    }

    @Test
    fun aFullScaleSignalIsAllClipped() {
        val m = MicLevelMonitor()
        m.feed(10, 1f)
        assertEquals(1f, m.clippedFraction(2000)!!, 0f)
    }

    @Test
    fun clippingIsTheShareOverTheWindowOnly() {
        val m = MicLevelMonitor()
        m.feed(25, 1f)     // 2 s clipped, then
        m.feed(25, 0.1f)   // 2 s clean: the last 2 s have none
        assertEquals(0f, m.clippedFraction(2000)!!, 0f)
        // Over the last 4 s, half the samples clipped.
        assertEquals(0.5f, m.clippedFraction(4000)!!, 0.01f)
    }

    @Test
    fun clippingIsUnknownBeforeAnything() {
        assertNull(MicLevelMonitor().clippedFraction(2000))
    }

    // ---- the reading

    @Test
    fun theReadingTakesTheOutputPeakAndTheRawLevelSeparately() {
        val output = MicLevelMonitor().apply { feed(5, 0.1f); feed(5, 0.5f) }  // peak -6 dBFS
        val raw = MicLevelMonitor().apply { feed(10, 0.01f) }                  // -40 dBFS
        val r = WakeMicLevel.measure(output, raw, calibrationOffsetDb = 4f, micGainDb = 3,
            score = 0.934f, threshold = 0.8f, wakeWord = "Hey Jarvis")!!
        assertEquals(-6.0f, r.levelDbfs, 0.1f)
        assertEquals(-40.0f, r.rawDbfs!!, 0.1f)
        assertEquals(-36.0f, r.calibratedDb!!, 0.1f)
        assertEquals(0f, r.clippedPercent, 0f)
        assertEquals(3, r.micGainDb)
        assertEquals(0.93f, r.score, 0f)
        assertEquals("Hey Jarvis", r.wakeWord)
    }

    @Test
    fun clippingIsReportedAsAPercentage() {
        val output = MicLevelMonitor().apply { feed(20, 0.2f); feed(5, 1f) }   // 5 of 25 frames
        val raw = MicLevelMonitor().apply { feed(25, 0.01f) }
        val r = WakeMicLevel.measure(output, raw, 0f, 10, 0.9f, 0.8f, "Hey Jarvis")!!
        assertEquals(20f, r.clippedPercent, 0.5f)
    }

    @Test
    fun noReadingBeforeTheOutputHasAnyAudio() {
        val raw = MicLevelMonitor().apply { feed(5, 0.1f) }
        assertNull(WakeMicLevel.measure(MicLevelMonitor(), raw, 0f, 0, 0.9f, 0.8f, "Hey Jarvis"))
    }

    @Test
    fun anUnknownRawLevelLeavesTheArbitrationLevelsOut() {
        val output = MicLevelMonitor().apply { feed(5, 0.5f) }
        val r = WakeMicLevel.measure(output, MicLevelMonitor(), 0f, 0, 0.9f, 0.8f, "Hey Jarvis")!!
        assertNull(r.rawDbfs)
        assertNull(r.calibratedDb)
    }
}
