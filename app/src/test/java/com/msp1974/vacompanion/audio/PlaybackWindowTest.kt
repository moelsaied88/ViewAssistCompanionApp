package com.msp1974.vacompanion.audio

import org.junit.Assert.*
import org.junit.Test

class PlaybackWindowTest {
    private val meter = PlaybackWindow()
    private val blank = ShortArray(1280)
    private val signal = ShortArray(1280) { if (it % 2 == 0) 4096 else -4096 }

    @Test fun exactSilenceAndSparseSamplesAreDifferent() {
        repeat(24) { assertNull(meter.observe(blank, 80L * it, true)) }
        val silence = meter.observe(blank, 1920, true)!!
        assertEquals(2000, silence.longestZeroMs)
        assertEquals(0, silence.peak)
        assertNull(silence.rmsDbfs)
        repeat(24) { assertNull(meter.observe(blank, 2000 + 80L * it, true)) }
        val tiny = meter.observe(blank.copyOf().apply { this[0] = 1 }, 3920, true)!!
        assertEquals(1920, tiny.longestZeroMs)
        assertEquals(1, tiny.peak)
        assertEquals(-135, tiny.rmsDbfs)
    }

    @Test fun onlyCountersCrossFrames() {
        val before = signal.copyOf()
        repeat(24) { i ->
            assertNull(meter.observe(signal, 80L * i, true,
                primary = if (i == 3) .51f else .04f, matched = i in 4..5))
        }
        val report = meter.observe(signal, 1920, true, primary = Float.NaN)!!
        assertArrayEquals(before, signal)
        assertEquals(32000, report.samples)
        assertEquals(-18, report.rmsDbfs)
        assertEquals(51, report.maxScorePercent)
        assertEquals(2, report.matchedFrames)
        assertEquals(0, report.longestZeroMs)
        assertFalse(PlaybackWindow::class.java.declaredFields.any { it.type.isArray })
    }

    @Test fun disableGapClockRollbackAndRecorderSwitchDiscardPartialMeasurements() {
        for (mode in 0..4) {
            meter.reset()
            repeat(24) { assertNull(meter.observe(signal, 80L * it, true, primary = .99f, matched = true)) }
            val start = when (mode) {
                1 -> 3000L
                2 -> 0L
                else -> 2000L
            }
            if (mode == 0) assertNull(meter.observe(signal, 1920, false))
            if (mode == 4) assertNull(meter.observe(ShortArray(0), 1920, true))
            val id = if (mode == 3) 1 else 0
            repeat(24) { assertNull(meter.observe(blank, start + 80L * it, true, id)) }
            val report = meter.observe(blank, start + 1920, true, id)!!
            assertEquals(0, report.peak)
            assertNull(report.maxScorePercent)
            assertEquals(0, report.matchedFrames)
        }
    }

    @Test fun variableChunksAndFullScaleDoNotOverflow() {
        val frame = ShortArray(1200) { Short.MIN_VALUE }
        repeat(26) { assertNull(meter.observe(frame, 75L * it, true, primary = 2f)) }
        val report = meter.observe(frame, 1950, true, primary = -1f)!!
        assertEquals(32400, report.samples)
        assertEquals(32768, report.peak)
        assertEquals(0, report.rmsDbfs)
        assertNull(report.maxScorePercent)
    }

    @Test fun lowerThanTheEmissionFilterIsStillMeasured() {
        repeat(24) { assertNull(meter.observe(blank, 80L * it, true, primary = .08f)) }
        assertEquals(8, meter.observe(blank, 1920, true, primary = .01f)!!.maxScorePercent)
    }
}
