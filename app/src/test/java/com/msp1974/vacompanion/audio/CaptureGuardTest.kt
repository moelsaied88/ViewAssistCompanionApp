package com.msp1974.vacompanion.audio

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class CaptureGuardTest {
    @Test fun positiveGainLimitsBothPolaritiesAndPreservesFrameLength() {
        val guard = PeakGuard()
        val pcm = ShortArray(1283) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }
        val clean = guard.apply(pcm, 10f)
        assertEquals(pcm.size, clean.size)
        assertTrue(clean.all { abs(it.toInt()) <= 31744 })
        assertTrue(clean.first() < -31000 && clean[1] > 31000)
        assertEquals(Short.MIN_VALUE, pcm.first())
    }

    @Test fun quietSpeechAndNegativeGainRemainUnchanged() {
        val guard = PeakGuard()
        val pcm = ShortArray(1280) { (it - 640).toShort() }
        for (db in listOf(-10f, 0f, 7f, 10f)) {
            assertArrayEquals(WebRtcMicProcessor.applyGainDb(pcm, db), guard.apply(pcm, db))
        }
    }

    @Test fun suddenPeakReleasesSmoothlyAndDoesNotHoldDownTheNextRequest() {
        val guard = PeakGuard()
        val original = ShortArray(1280) { 1000 }
        val spike = original.copyOf().also { it[1279] = 26000 }
        assertTrue(guard.apply(spike, 10f).last() < 32000)
        val rising = guard.apply(original, 10f)
        assertTrue(rising.first() < rising.last())
        assertTrue(rising.last() < 3162)
        repeat(3) { guard.apply(original, 10f) }
        assertEquals(3162, guard.apply(original, 10f).first().toInt())
        guard.apply(spike, 10f)
        guard.reset()
        assertEquals(3162, guard.apply(original, 10f).first().toInt())
    }

    @Test fun fastPathIncludesOnlyBoundedTailAndNoWakeCheck() = runBlocking {
        val mic = MutableSharedFlow<ShortArray>(extraBufferCapacity = 80)
        val ring = PreRollRing(mic, this)
        ring.start()
        repeat(6) { yield() }
        for (n in 1..25) mic.emit(ShortArray(1280) { n.toShort() })
        repeat(6) { yield() }
        val quick = DetectionBuffer.command(ring, 0)
        val delayed = DetectionBuffer.command(ring, 4000)
        val checked = DetectionBuffer(ring)
        try {
            assertEquals(0, quick.preRollMs)
            assertEquals(0, delayed.preRollMs)
            assertEquals(2000, checked.preRollMs)
            mic.emit(ShortArray(1280) { 26 })
            withTimeout(2000L) {
                assertEquals(listOf(25, 26), quick.frames.take(2).toList().map { it.first().toInt() })
                assertEquals(listOf(23, 24, 25, 26), delayed.frames.take(4).toList().map { it.first().toInt() })
            }
        } finally {
            quick.cancel()
            delayed.cancel()
            checked.cancel()
            ring.stop()
        }
    }

    @Test fun gatingSilenceExpiresOldSpeechFromTheNoiseEstimate() {
        val level = MicLevelMonitor()
        repeat(64) { level.update(ShortArray(1280) { 3600 }) }
        assertEquals(-28f, level.wakeLevels().followUpMinimum(), .001f)
        repeat(64) { level.update(ShortArray(1280)) }
        assertEquals(-42f, level.wakeLevels().followUpMinimum(), .001f)
    }
}
