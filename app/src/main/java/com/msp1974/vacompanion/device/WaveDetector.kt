package com.msp1974.vacompanion.device

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * One look at how the picture changed between two camera frames: where the change is, across the
 * picture (0 = one side, 1 = the other), and how much of the picture changed (0..1).
 */
data class WaveSample(val position: Float, val area: Float, val shift: Int = 0)

/** A hand wave: how many times the movement changed direction, and the average share of the
 *  picture that was moving while it did. */
data class WaveDetection(val reversals: Int, val area: Float)

/**
 * How strict [WaveDetector] is. The "Wave to stop" sensitivity setting picks one of the presets.
 *
 * @property minReversals changes of direction that make a wave.
 * @property minSwing the share of the picture's width each swing must cover, so jitter doesn't count.
 * @property minArea at least this share of the picture must change between frames: a hand close
 *  to the device, not someone across the room.
 * @property maxArea more than this is the whole picture changing (a light, the camera adjusting or
 *  reframing), not a hand.
 * @property maxGapMs movement that stops for longer than this ends the gesture.
 * @property windowMs the changes of direction must all fall within this long.
 */
data class WaveThresholds(
    val minReversals: Int,
    val minSwing: Float,
    val minArea: Float,
    val maxArea: Float,
    val maxGapMs: Long,
    val windowMs: Long,
) {
    companion object {
        /** Back-forth-back-forth, close by: the first, strictest version. */
        val LOW = WaveThresholds(3, 0.12f, 0.10f, 0.70f, 500, 1500)
        val NORMAL = WaveThresholds(2, 0.10f, 0.07f, 0.75f, 600, 1750)
        /** Back-forth-back is enough, from a little further away. The default for now: the
         *  stricter version never triggered on a Portal. */
        val HIGH = WaveThresholds(2, 0.08f, 0.04f, 0.80f, 700, 2000)

        /** The preset for the setting's value ("low", "normal" or "high"); anything else is high. */
        fun forSensitivity(sensitivity: String): WaveThresholds = when (sensitivity) {
            "low" -> LOW
            "normal" -> NORMAL
            else -> HIGH
        }
    }
}

/**
 * What [WaveDetector] saw since the stats were last taken, for the "Wave stats" log line.
 *
 * @property samples frames compared.
 * @property inWindow those whose changed area was inside the thresholds' window.
 * @property peakArea the largest share of the picture that changed between two frames.
 * @property largestSwing the largest swing of the movement's middle, as a share of the width.
 * @property maxReversals the most changes of direction seen inside the window at once.
 * @property overAreaResets gestures thrown away because nearly the whole picture changed.
 * @property peakShift the largest brightness change of the whole picture (0..255) taken out
 *  before measuring, from the camera adjusting its exposure.
 */
data class WaveStats(
    val samples: Int,
    val inWindow: Int,
    val peakArea: Float,
    val largestSwing: Float,
    val maxReversals: Int,
    val overAreaResets: Int,
    val peakShift: Int,
)

/**
 * Recognises a deliberate side-to-side hand wave close to the camera, for "wave to stop".
 *
 * Fed with [WaveSample]s from consecutive frames (see [measure]). A wave is a large patch of
 * movement whose middle swings back and forth: [WaveThresholds.minReversals] changes of
 * direction, each a swing of at least [WaveThresholds.minSwing] of the picture's width, within
 * [WaveThresholds.windowMs]. Only frames where a big enough share of the picture changes count,
 * so a hand close to the device does and someone across the room doesn't. A person walking past
 * moves one way only, so makes no reversals; a light switched on or the camera adjusting changes
 * nearly everything at once and is ignored.
 *
 * Pure Kotlin with no Android types, so it can be unit tested with made-up samples. Not thread
 * safe: feed it from one thread (the camera's analysis thread).
 */
class WaveDetector(
    private val thresholds: WaveThresholds = WaveThresholds.HIGH,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    companion object {
        /** After a wave, ignore the camera for this long so one wave acts once. */
        const val COOLDOWN_MS = 3000L

        /** The size of the small greyscale picture compared between frames. */
        const val GRID_WIDTH = 40
        const val GRID_HEIGHT = 30
        /** A cell whose brightness (0..255) changes by more than this, beyond the change of the
         *  whole picture, has changed. */
        const val PIXEL_THRESHOLD = 25

        /**
         * Shrinks a frame's brightness plane (the Y plane of a YUV frame) to a [gridWidth] x
         * [gridHeight] greyscale picture, each cell the average of a 2x2 block at its middle.
         * Reads the buffer by index only, so its position is left as it was for anyone reading it
         * after this. The picture stays in memory: it is never saved or sent anywhere.
         */
        fun sampleGrid(
            buffer: ByteBuffer, rowStride: Int, pixelStride: Int, width: Int, height: Int,
            gridWidth: Int = GRID_WIDTH, gridHeight: Int = GRID_HEIGHT,
        ): IntArray {
            val grid = IntArray(gridWidth * gridHeight)
            val limit = buffer.limit()
            for (gy in 0 until gridHeight) {
                val y = ((gy * 2 + 1) * height / (gridHeight * 2)).coerceAtMost(height - 2).coerceAtLeast(0)
                for (gx in 0 until gridWidth) {
                    val x = ((gx * 2 + 1) * width / (gridWidth * 2)).coerceAtMost(width - 2).coerceAtLeast(0)
                    var sum = 0
                    for (dy in 0..1) for (dx in 0..1) {
                        val i = (y + dy) * rowStride + (x + dx) * pixelStride
                        sum += if (i < limit) buffer.get(i).toInt() and 0xFF else 0
                    }
                    grid[gy * gridWidth + gx] = sum / 4
                }
            }
            return grid
        }

        /**
         * Compares two pictures from [sampleGrid]: the share of cells that changed, and where
         * across the picture the changed cells are on average. [alongX] is false when the frame
         * is turned a quarter turn from upright, so that side to side for the person is the
         * frame's vertical.
         *
         * The picture's median change is taken off every cell first: the Portal's camera adjusts
         * its exposure by itself (it follows faces), which brightens or darkens the whole picture
         * at once and is not movement. A hand covers well under half the picture, so it doesn't
         * move the median.
         */
        fun measure(
            previous: IntArray, current: IntArray, alongX: Boolean,
            gridWidth: Int = GRID_WIDTH, gridHeight: Int = GRID_HEIGHT,
            threshold: Int = PIXEL_THRESHOLD,
        ): WaveSample {
            val cellCount = gridWidth * gridHeight
            val shift = medianChange(previous, current, cellCount)
            var count = 0
            var sum = 0L
            for (gy in 0 until gridHeight) {
                for (gx in 0 until gridWidth) {
                    val i = gy * gridWidth + gx
                    if (abs(current[i] - previous[i] - shift) > threshold) {
                        count++
                        sum += if (alongX) gx else gy
                    }
                }
            }
            if (count == 0) return WaveSample(0.5f, 0f, shift)
            val cells = if (alongX) gridWidth else gridHeight
            return WaveSample((sum.toFloat() / count + 0.5f) / cells, count.toFloat() / cellCount, shift)
        }

        /** The median of (current - previous) over the cells, by a histogram of -255..255. */
        private fun medianChange(previous: IntArray, current: IntArray, cellCount: Int): Int {
            val histogram = IntArray(511)
            for (i in 0 until cellCount) histogram[(current[i] - previous[i]).coerceIn(-255, 255) + 255]++
            var seen = 0
            for (bin in histogram.indices) {
                seen += histogram[bin]
                if (seen * 2 >= cellCount) return bin - 255
            }
            return 0
        }
    }

    // The swing in progress: +1 moving towards higher positions, -1 lower, 0 not yet known.
    private var direction = 0
    // The furthest point of the swing in progress, and when it was reached.
    private var extreme = 0f
    private var extremeTimeMs = 0L
    // The range seen before the first direction is known.
    private var low = Float.NaN
    private var high = Float.NaN
    private var lastMovingMs = -1L
    private val reversalTimes = ArrayDeque<Long>()
    private val areas = ArrayDeque<Pair<Long, Float>>()
    private var cooldownUntilMs = Long.MIN_VALUE

    // Since the stats were last taken (see takeStats).
    private var statSamples = 0
    private var statInWindow = 0
    private var statPeakArea = 0f
    private var statLargestSwing = 0f
    private var statMaxReversals = 0
    private var statOverAreaResets = 0
    private var statPeakShift = 0

    /** Forgets the gesture in progress (not the cooldown or the stats). */
    fun reset() {
        direction = 0
        extreme = 0f
        extremeTimeMs = 0L
        low = Float.NaN
        high = Float.NaN
        lastMovingMs = -1L
        reversalTimes.clear()
        areas.clear()
    }

    /** What was seen since the last call, then starts counting again. */
    fun takeStats(): WaveStats {
        val stats = WaveStats(
            statSamples, statInWindow, statPeakArea, statLargestSwing,
            statMaxReversals, statOverAreaResets, statPeakShift,
        )
        statSamples = 0
        statInWindow = 0
        statPeakArea = 0f
        statLargestSwing = 0f
        statMaxReversals = 0
        statOverAreaResets = 0
        statPeakShift = 0
        return stats
    }

    /**
     * Adds the change measured at [timeMs] (any steadily increasing clock). Returns the wave when
     * this sample completes one, otherwise null.
     */
    fun addSample(timeMs: Long, sample: WaveSample): WaveDetection? {
        statSamples++
        statPeakArea = maxOf(statPeakArea, sample.area)
        statPeakShift = maxOf(statPeakShift, abs(sample.shift))
        if (timeMs < cooldownUntilMs) return null

        if (sample.area > thresholds.maxArea) {
            // The whole picture changed: not a hand. Start again.
            statOverAreaResets++
            reset()
            return null
        }
        if (sample.area < thresholds.minArea) {
            // Too little movement. A hand slows at each end of its swing, so a short gap is fine.
            if (lastMovingMs >= 0 && timeMs - lastMovingMs > thresholds.maxGapMs) reset()
            return null
        }
        statInWindow++
        if (lastMovingMs >= 0 && timeMs - lastMovingMs > thresholds.maxGapMs) reset()
        lastMovingMs = timeMs
        areas.addLast(timeMs to sample.area)
        while (areas.isNotEmpty() && areas.first().first < timeMs - thresholds.windowMs) areas.removeFirst()

        val position = sample.position
        when (direction) {
            0 -> {
                low = if (low.isNaN()) position else minOf(low, position)
                high = if (high.isNaN()) position else maxOf(high, position)
                statLargestSwing = maxOf(statLargestSwing, high - low)
                if (position - low >= thresholds.minSwing) startSwing(1, position, timeMs)
                else if (high - position >= thresholds.minSwing) startSwing(-1, position, timeMs)
            }
            else -> {
                val further = if (direction > 0) position > extreme else position < extreme
                if (further) {
                    extreme = position
                    extremeTimeMs = timeMs
                } else {
                    val swing = abs(extreme - position)
                    statLargestSwing = maxOf(statLargestSwing, swing)
                    if (swing >= thresholds.minSwing) {
                        // Turned back by a full swing: the turn was at the furthest point.
                        reversalTimes.addLast(extremeTimeMs)
                        startSwing(-direction, position, timeMs)
                    }
                }
            }
        }

        while (reversalTimes.isNotEmpty() && reversalTimes.first() < timeMs - thresholds.windowMs) {
            reversalTimes.removeFirst()
        }
        statMaxReversals = maxOf(statMaxReversals, reversalTimes.size)
        if (reversalTimes.size < thresholds.minReversals) return null

        val detection = WaveDetection(reversalTimes.size, areas.map { it.second }.average().toFloat())
        cooldownUntilMs = timeMs + cooldownMs
        reset()
        return detection
    }

    private fun startSwing(newDirection: Int, position: Float, timeMs: Long) {
        direction = newDirection
        extreme = position
        extremeTimeMs = timeMs
    }
}
