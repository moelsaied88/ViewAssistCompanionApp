package com.msp1974.vacompanion.device

import java.nio.ByteBuffer
import kotlin.math.abs

/**
 * One look at how the picture changed between two camera frames: where the change is, across the
 * picture (0 = one side, 1 = the other), and how much of the picture changed (0..1).
 */
data class WaveSample(val position: Float, val area: Float)

/** A hand wave: how many times the movement changed direction, and the average share of the
 *  picture that was moving while it did. */
data class WaveDetection(val reversals: Int, val area: Float)

/**
 * Recognises a deliberate side-to-side hand wave close to the camera, for "wave to stop".
 *
 * Fed with [WaveSample]s from consecutive frames (see [measure]). A wave is a large patch of
 * movement whose middle swings back and forth: at least [minReversals] changes of direction, each
 * a swing of at least [minSwing] of the picture's width, within [windowMs]. Only frames where a
 * big share of the picture changes count, so a hand close to the device does and someone across
 * the room doesn't. A person walking past moves one way only, so makes no reversals; a light
 * switched on or the camera adjusting changes nearly everything at once and is ignored.
 *
 * Pure Kotlin with no Android types, so it can be unit tested with made-up samples. Not thread
 * safe: feed it from one thread (the camera's analysis thread).
 */
class WaveDetector(
    private val windowMs: Long = WINDOW_MS,
    private val minReversals: Int = MIN_REVERSALS,
    private val minArea: Float = MIN_AREA,
    private val maxArea: Float = MAX_AREA,
    private val minSwing: Float = MIN_SWING,
    private val maxGapMs: Long = MAX_GAP_MS,
    private val cooldownMs: Long = COOLDOWN_MS,
) {
    companion object {
        /** The direction changes must all fall within this long. */
        const val WINDOW_MS = 1500L
        /** Back-forth-back-forth: three changes of direction. */
        const val MIN_REVERSALS = 3
        /** At least this share of the picture must change between frames: a hand close to the
         *  device, not someone across the room. */
        const val MIN_AREA = 0.10f
        /** More than this is the whole picture changing (a light, the camera adjusting), not a hand. */
        const val MAX_AREA = 0.70f
        /** Each swing must cover at least this share of the picture's width, so jitter doesn't count. */
        const val MIN_SWING = 0.12f
        /** Movement that stops for longer than this ends the gesture. */
        const val MAX_GAP_MS = 500L
        /** After a wave, ignore the camera for this long so one wave acts once. */
        const val COOLDOWN_MS = 3000L

        /** The size of the small greyscale picture compared between frames. */
        const val GRID_WIDTH = 40
        const val GRID_HEIGHT = 30
        /** A cell whose brightness (0..255) changes by more than this has changed. */
        const val PIXEL_THRESHOLD = 30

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
         */
        fun measure(
            previous: IntArray, current: IntArray, alongX: Boolean,
            gridWidth: Int = GRID_WIDTH, gridHeight: Int = GRID_HEIGHT,
            threshold: Int = PIXEL_THRESHOLD,
        ): WaveSample {
            var count = 0
            var sum = 0L
            for (gy in 0 until gridHeight) {
                for (gx in 0 until gridWidth) {
                    val i = gy * gridWidth + gx
                    if (abs(current[i] - previous[i]) > threshold) {
                        count++
                        sum += if (alongX) gx else gy
                    }
                }
            }
            if (count == 0) return WaveSample(0.5f, 0f)
            val cells = if (alongX) gridWidth else gridHeight
            return WaveSample((sum.toFloat() / count + 0.5f) / cells, count.toFloat() / (gridWidth * gridHeight))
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

    /** Forgets the gesture in progress (not the cooldown). */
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

    /**
     * Adds the change measured at [timeMs] (any steadily increasing clock). Returns the wave when
     * this sample completes one, otherwise null.
     */
    fun addSample(timeMs: Long, sample: WaveSample): WaveDetection? {
        if (timeMs < cooldownUntilMs) return null

        if (sample.area > maxArea) {
            // The whole picture changed: not a hand. Start again.
            reset()
            return null
        }
        if (sample.area < minArea) {
            // Too little movement. A hand slows at each end of its swing, so a short gap is fine.
            if (lastMovingMs >= 0 && timeMs - lastMovingMs > maxGapMs) reset()
            return null
        }
        if (lastMovingMs >= 0 && timeMs - lastMovingMs > maxGapMs) reset()
        lastMovingMs = timeMs
        areas.addLast(timeMs to sample.area)
        while (areas.isNotEmpty() && areas.first().first < timeMs - windowMs) areas.removeFirst()

        val position = sample.position
        when (direction) {
            0 -> {
                low = if (low.isNaN()) position else minOf(low, position)
                high = if (high.isNaN()) position else maxOf(high, position)
                if (position - low >= minSwing) startSwing(1, position, timeMs)
                else if (high - position >= minSwing) startSwing(-1, position, timeMs)
            }
            else -> {
                val further = if (direction > 0) position > extreme else position < extreme
                if (further) {
                    extreme = position
                    extremeTimeMs = timeMs
                } else if (abs(extreme - position) >= minSwing) {
                    // Turned back by a full swing: the turn was at the furthest point.
                    reversalTimes.addLast(extremeTimeMs)
                    startSwing(-direction, position, timeMs)
                }
            }
        }

        while (reversalTimes.isNotEmpty() && reversalTimes.first() < timeMs - windowMs) reversalTimes.removeFirst()
        if (reversalTimes.size < minReversals) return null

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
