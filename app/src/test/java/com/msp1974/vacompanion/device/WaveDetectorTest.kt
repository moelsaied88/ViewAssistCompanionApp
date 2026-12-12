package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin

class WaveDetectorTest {

    // The camera is sampled about 10 times a second.
    private val stepMs = 100L

    /**
     * A hand waving side to side: the middle of the movement swings sinusoidally around the
     * centre, and the share of the picture that changes is largest mid-swing and smallest where
     * the hand turns, as it is for a real hand.
     */
    private fun wave(
        startMs: Long, durationMs: Long, hz: Double = 2.0, amplitude: Double = 0.22, peakArea: Double = 0.25,
    ): List<Pair<Long, WaveSample>> =
        (0 until durationMs / stepMs).map { i ->
            val t = startMs + i * stepMs
            val phase = 2 * PI * hz * (t - startMs) / 1000.0
            val position = 0.5 + amplitude * sin(phase)
            val speed = abs(cos(phase))
            t to WaveSample(position.toFloat(), (peakArea * (0.3 + 0.7 * speed)).toFloat())
        }

    private fun run(detector: WaveDetector, samples: List<Pair<Long, WaveSample>>): List<Pair<Long, WaveDetection>> =
        samples.mapNotNull { (t, s) -> detector.addSample(t, s)?.let { t to it } }

    @Test
    fun aHandWaveCloseToTheCameraIsDetected() {
        val detections = run(WaveDetector(), wave(0, 1500))
        assertEquals(1, detections.size)
        val (time, wave) = detections.first()
        assertTrue("found within the window, at $time ms", time <= 1500)
        assertTrue(wave.reversals >= WaveThresholds.HIGH.minReversals)
        assertTrue(wave.area >= WaveThresholds.HIGH.minArea)
    }

    @Test
    fun aHandWaveIsDetectedAtEverySensitivity() {
        for (thresholds in listOf(WaveThresholds.LOW, WaveThresholds.NORMAL, WaveThresholds.HIGH)) {
            assertEquals("$thresholds", 1, run(WaveDetector(thresholds), wave(0, 1500)).size)
        }
    }

    @Test
    fun highSensitivityTakesLessThanLow() {
        // Back-forth-back, a smaller swing, from a little further away.
        val short = wave(0, 1000, amplitude = 0.1, peakArea = 0.09)
        assertEquals(1, run(WaveDetector(WaveThresholds.HIGH), short).size)
        assertTrue(run(WaveDetector(WaveThresholds.LOW), short).isEmpty())
    }

    @Test
    fun theSettingPicksThePreset() {
        assertEquals(WaveThresholds.LOW, WaveThresholds.forSensitivity("low"))
        assertEquals(WaveThresholds.NORMAL, WaveThresholds.forSensitivity("normal"))
        assertEquals(WaveThresholds.HIGH, WaveThresholds.forSensitivity("high"))
        assertEquals(WaveThresholds.HIGH, WaveThresholds.forSensitivity(""))
    }

    @Test
    fun aSlowerWaveIsStillDetected() {
        assertEquals(1, run(WaveDetector(), wave(0, 2000, hz = 1.3)).size)
        assertEquals(1, run(WaveDetector(WaveThresholds.LOW), wave(0, 2000, hz = 1.3)).size)
    }

    @Test
    fun aPersonWalkingPastDoesNotCount() {
        // Across the whole picture in two seconds, close enough to change a third of it, with a
        // little jitter from arms and legs.
        val samples = (0 until 20).map { i ->
            val jitter = if (i % 2 == 0) 0.03f else -0.03f
            i * stepMs to WaveSample(0.05f + i * 0.045f + jitter, 0.33f)
        }
        assertTrue(run(WaveDetector(), samples).isEmpty())
    }

    @Test
    fun walkingAcrossAndBackDoesNotCount() {
        val across = (0 until 15).map { i -> i * stepMs to WaveSample(0.1f + i * 0.055f, 0.3f) }
        val back = (0 until 15).map { i -> (1500 + i * stepMs) to WaveSample(0.9f - i * 0.055f, 0.3f) }
        assertTrue(run(WaveDetector(), across + back).isEmpty())
    }

    @Test
    fun aWaveFarFromTheCameraIsTooSmall() {
        assertTrue(run(WaveDetector(), wave(0, 2000, peakArea = 0.03)).isEmpty())
        assertTrue(run(WaveDetector(WaveThresholds.LOW), wave(0, 2000, peakArea = 0.06)).isEmpty())
    }

    @Test
    fun aSmallTwitchIsNotAWave() {
        assertTrue(run(WaveDetector(), wave(0, 2000, amplitude = 0.025)).isEmpty())
    }

    @Test
    fun theWholePictureChangingIsNotAWave() {
        // A light switched on, or the camera reframing: nearly every cell changes.
        val samples = wave(0, 2000).map { (t, s) -> t to s.copy(area = 0.95f) }
        val detector = WaveDetector()
        assertTrue(run(detector, samples).isEmpty())
        assertEquals(samples.size, detector.takeStats().overAreaResets)
    }

    @Test
    fun swingsTooFarApartAreNotAWave() {
        // One change of direction every 2.5 s: never two inside the 2 s window.
        assertTrue(run(WaveDetector(), wave(0, 8000, hz = 0.2)).isEmpty())
    }

    @Test
    fun aPauseInTheMovementStartsAgain() {
        // One reversal, a second of stillness, then one more: not two in a row.
        val first = listOf(0.4f, 0.5f, 0.6f, 0.5f, 0.4f).mapIndexed { i, p -> i * stepMs to WaveSample(p, 0.2f) }
        val still = (5 until 15).map { i -> i * stepMs to WaveSample(0.5f, 0f) }
        val second = listOf(0.4f, 0.5f, 0.6f, 0.5f).mapIndexed { i, p -> (1500 + i * stepMs) to WaveSample(p, 0.2f) }
        assertTrue(run(WaveDetector(), first + still + second).isEmpty())
    }

    @Test
    fun oneWaveActsOnceThenWaitsForTheCooldown() {
        val detector = WaveDetector()
        // Keeping on waving for three seconds: only the first wave counts.
        val keepWaving = run(detector, wave(0, 3000))
        assertEquals(1, keepWaving.size)
        val firstAt = keepWaving.first().first
        // Once the cooldown is over, a new wave counts again.
        val later = run(detector, wave(firstAt + WaveDetector.COOLDOWN_MS, 1500))
        assertEquals(1, later.size)
        assertTrue(later.first().first >= firstAt + WaveDetector.COOLDOWN_MS)
    }

    @Test
    fun statsDescribeWhatWasSeenAndStartAgainOnceTaken() {
        val detector = WaveDetector()
        val samples = wave(0, 1000, amplitude = 0.04) // a swing too small to count
        run(detector, samples)
        val stats = detector.takeStats()
        assertEquals(samples.size, stats.samples)
        assertEquals(samples.size, stats.inWindow)
        assertEquals(0.25f, stats.peakArea, 0.01f)
        assertTrue(stats.largestSwing in 0.05f..0.08f)
        assertEquals(0, stats.maxReversals)
        assertEquals(0, stats.overAreaResets)
        assertEquals(WaveStats(0, 0, 0f, 0f, 0, 0, 0), detector.takeStats())
    }

    @Test
    fun measuresWhereAndHowMuchThePictureChanged() {
        val w = WaveDetector.GRID_WIDTH
        val h = WaveDetector.GRID_HEIGHT
        val previous = IntArray(w * h) { 100 }
        // A bright patch over the right-hand quarter of the picture, top half.
        val current = IntArray(w * h) { i -> if (i % w >= w * 3 / 4 && i / w < h / 2) 200 else 100 }
        val sample = WaveDetector.measure(previous, current, alongX = true)
        assertEquals(0.125f, sample.area, 0.001f)
        assertEquals(0.875f, sample.position, 0.01f)
        // On a frame turned a quarter turn, side to side is the frame's vertical.
        val turned = WaveDetector.measure(previous, current, alongX = false)
        assertEquals(0.25f, turned.position, 0.01f)
        // Small changes are camera noise.
        val noisy = IntArray(w * h) { i -> 100 + (i % 7) * 3 }
        assertEquals(0f, WaveDetector.measure(previous, noisy, alongX = true).area, 0f)
    }

    @Test
    fun theWholePictureGettingBrighterIsNotMovement() {
        val w = WaveDetector.GRID_WIDTH
        val h = WaveDetector.GRID_HEIGHT
        val previous = IntArray(w * h) { i -> 60 + (i % 11) * 5 }
        // The camera raised its exposure: every cell 40 brighter.
        val brighter = IntArray(w * h) { i -> previous[i] + 40 }
        val sample = WaveDetector.measure(previous, brighter, alongX = true)
        assertEquals(0f, sample.area, 0f)
        assertEquals(40, sample.shift)
        // A hand over the left quarter while that happens still shows.
        val withHand = IntArray(w * h) { i -> if (i % w < w / 4) 230 else previous[i] + 40 }
        val hand = WaveDetector.measure(previous, withHand, alongX = true)
        assertEquals(0.25f, hand.area, 0.01f)
        assertEquals(0.125f, hand.position, 0.01f)
    }

    @Test
    fun shrinksAFrameWithPaddedRowsAndLeavesTheBufferWhereItWas() {
        val width = 320
        val height = 240
        val rowStride = 336
        val buffer = ByteBuffer.allocate(rowStride * height)
        for (y in 0 until height) for (x in 0 until width) {
            buffer.put(y * rowStride + x, (if (x < width / 2) 20 else 220).toByte())
        }
        val grid = WaveDetector.sampleGrid(buffer, rowStride, 1, width, height)
        assertEquals(0, buffer.position())
        assertEquals(WaveDetector.GRID_WIDTH * WaveDetector.GRID_HEIGHT, grid.size)
        assertEquals(20, grid[0])
        assertEquals(220, grid[WaveDetector.GRID_WIDTH - 1])
        assertEquals(220, grid[grid.size - 1])
    }

    @Test
    fun noChangeMeasuresNothing() {
        val frame = IntArray(WaveDetector.GRID_WIDTH * WaveDetector.GRID_HEIGHT) { 128 }
        val sample = WaveDetector.measure(frame, frame.copyOf(), alongX = true)
        assertEquals(0f, sample.area, 0f)
        assertNull(WaveDetector().addSample(0, sample))
        assertNotNull(sample)
    }
}
