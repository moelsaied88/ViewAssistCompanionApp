package com.msp1974.vacompanion.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs
import kotlin.random.Random

class EchoAlignerTest {
    @Test
    fun reacquireEchoAfterPlaybackGapWithoutJumpingInSilence() {
        val aligner = EchoAligner()
        run(aligner, 3.0, 1600)
        val held = aligner.delaySamples
        assertTrue(abs(aligner.estimateSamples - 1600) <= 4)
        val zero = ShortArray(160)
        val out = ShortArray(160)
        repeat(300) { aligner.process(zero, 0, zero, 0, out, 0, 160) }
        assertEquals(held, aligner.delaySamples)
        assertEquals(-1, aligner.estimateSamples)
        run(aligner, 4.0, 3200)
        assertTrue(abs(aligner.estimateSamples - 3200) <= 4)
    }


    private val frame = 160
    private val margin = EchoAligner.MARGIN_SAMPLES

    /** Plays [seconds] of noise as the reference, with its echo [delay] samples later in the mic. */
    private fun run(
        aligner: EchoAligner,
        seconds: Double,
        delay: Int,
        echoGain: Double = 0.5,
        roomNoise: Double = 300.0,
        random: Random = Random(1),
        history: ShortArray = ShortArray(16_000 * 20),
        start: Int = 0,
    ): ShortArray {
        val frames = (seconds * 100).toInt()
        val mic = ShortArray(frame)
        val ref = ShortArray(frame)
        val out = ShortArray(frame)
        for (f in 0 until frames) {
            for (i in 0 until frame) {
                val t = start + f * frame + i
                history[t] = (random.nextDouble(-1.0, 1.0) * 6_000).toInt().toShort()
                ref[i] = history[t]
                val echo = if (t - delay >= 0) history[t - delay] * echoGain else 0.0
                mic[i] = (echo + random.nextDouble(-1.0, 1.0) * roomNoise).toInt().toShort()
            }
            aligner.process(mic, 0, ref, 0, out, 0, frame)
        }
        return out
    }

    @Test
    fun startsFromTheDelayTheTimestampsGive() {
        val aligner = EchoAligner(leadSamples = 640)
        assertEquals(640 - margin, aligner.delaySamples)
        assertEquals(-1, aligner.estimateSamples)
    }

    @Test
    fun findsTheDelayToTheEcho() {
        val aligner = EchoAligner()
        run(aligner, seconds = 3.0, delay = 1_600)
        assertTrue("estimate ${aligner.estimateSamples}", abs(aligner.estimateSamples - 1_600) <= 4)
        assertTrue("applied ${aligner.delaySamples}", abs(aligner.delaySamples - (1_600 - margin)) <= 4)
        assertTrue("confidence ${aligner.confidence}", aligner.confidence >= EchoAligner.CONFIDENCE_THRESHOLD)
        assertEquals(1, aligner.changes)
    }

    @Test
    fun findsAShortDelayAndALongOne() {
        for (delay in listOf(100, 6_000)) {
            val aligner = EchoAligner()
            run(aligner, seconds = 3.0, delay = delay)
            assertTrue("delay $delay: estimate ${aligner.estimateSamples}", abs(aligner.estimateSamples - delay) <= 4)
        }
    }

    @Test
    fun findsAQuietEchoUnderRoomNoise() {
        val aligner = EchoAligner()
        // Echo about 20 dB under the room noise.
        run(aligner, seconds = 4.0, delay = 2_000, echoGain = 0.02, roomNoise = 1_000.0)
        assertTrue("estimate ${aligner.estimateSamples}", abs(aligner.estimateSamples - 2_000) <= 4)
    }

    @Test
    fun keepsTheDefaultWhenTheMicHasNoEcho() {
        val aligner = EchoAligner()
        run(aligner, seconds = 5.0, delay = 1_600, echoGain = 0.0)
        assertEquals(EchoAligner.DEFAULT_LEAD_SAMPLES - margin, aligner.delaySamples)
        assertEquals(0, aligner.changes)
        assertTrue("confidence ${aligner.confidence}", aligner.confidence < EchoAligner.CONFIDENCE_THRESHOLD)
    }

    @Test
    fun learnsNothingWhileNothingPlays() {
        val aligner = EchoAligner()
        val silence = ShortArray(frame)
        val out = ShortArray(frame)
        repeat(500) { aligner.process(silence, 0, silence, 0, out, 0, frame) }
        assertEquals(0, aligner.estimates)
        assertEquals(EchoAligner.DEFAULT_LEAD_SAMPLES - margin, aligner.delaySamples)
    }

    @Test
    fun followsADelayThatChanges() {
        val aligner = EchoAligner()
        val history = ShortArray(16_000 * 20)
        val random = Random(7)
        run(aligner, seconds = 3.0, delay = 1_000, random = random, history = history)
        assertTrue(abs(aligner.delaySamples - (1_000 - margin)) <= 4)
        run(aligner, seconds = 5.0, delay = 4_000, random = random, history = history, start = 300 * frame)
        assertTrue("applied ${aligner.delaySamples}", abs(aligner.delaySamples - (4_000 - margin)) <= 4)
    }

    @Test
    fun alignedReferenceIsTheReferenceDelayed() {
        val aligner = EchoAligner(leadSamples = 64 + 300)
        assertEquals(300, aligner.delaySamples)
        val ref = ShortArray(frame * 4) { (it + 1).toShort() }
        val mic = ShortArray(frame * 4)
        val out = ShortArray(frame * 4)
        for (f in 0 until 4) aligner.process(mic, f * frame, ref, f * frame, out, f * frame, frame)
        val expected = ShortArray(frame * 4) { if (it < 300) 0 else (it - 300 + 1).toShort() }
        assertArrayEquals(expected, out)
    }

    @Test
    fun alignedReferenceLinesUpWithTheEcho() {
        val aligner = EchoAligner()
        val history = ShortArray(16_000 * 20)
        run(aligner, seconds = 3.0, delay = 1_600, echoGain = 1.0, roomNoise = 0.0, history = history)
        // The last frame's aligned reference is the reference [delaySamples] back.
        val out = run(aligner, seconds = 0.01, delay = 1_600, echoGain = 1.0, roomNoise = 0.0, history = history, start = 300 * frame)
        val end = 301 * frame
        for (i in 0 until frame) {
            assertEquals(history[end - frame + i - aligner.delaySamples], out[i])
        }
    }

    @Test
    fun fftMatchesTheDirectTransform() {
        val n = 16
        val fft = EchoAligner.Fft(n)
        val random = Random(3)
        val xr = FloatArray(n) { random.nextFloat() }
        val xi = FloatArray(n) { random.nextFloat() }
        val re = xr.copyOf()
        val im = xi.copyOf()
        fft.transform(re, im)
        for (k in 0 until n) {
            var sr = 0.0
            var si = 0.0
            for (t in 0 until n) {
                val a = -2 * Math.PI * k * t / n
                sr += xr[t] * Math.cos(a) - xi[t] * Math.sin(a)
                si += xr[t] * Math.sin(a) + xi[t] * Math.cos(a)
            }
            assertEquals(sr, re[k].toDouble(), 1e-4)
            assertEquals(si, im[k].toDouble(), 1e-4)
        }
    }
}
