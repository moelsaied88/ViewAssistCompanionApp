package com.msp1974.vacompanion.audio

import kotlin.math.log10

/**
 * How loud the microphone has been lately. The one the microphone stream calls `level` is fed the
 * raw signal before any processing. That matters: WebRTC's gain control brings whatever it is given
 * up to speech loudness, so only the raw level says how loud (and so how near) the speaker was.
 * The one it calls `outputLevel` is fed what comes out after WebRTC and the `mic_gain` setting, i.e.
 * what the wake word engine and Home Assistant receive; that one also counts clipped samples.
 *
 * Levels are the RMS of each frame in dBFS (0 is full scale, so they are negative).
 *
 * [update] is called from the microphone's read thread and the rest from elsewhere.
 */
class MicLevelMonitor {

    private class Frame(val durationMs: Float, val levelDb: Float, val samples: Int, val clipped: Int)

    private val frames = ArrayDeque<Frame>()
    private var framesMs = 0f
    private val roomNoise = RoomNoise()

    @Synchronized
    fun update(frame: ShortArray, sampleRate: Int = VACAAudioFormat.SAMPLE_RATE_HZ) {
        if (frame.isEmpty()) return
        var sum = 0.0
        var clipped = 0
        for (s in frame) {
            val v = s / 32768.0
            sum += v * v
            if (s >= CLIP_SAMPLE || s <= -CLIP_SAMPLE) clipped++
        }
        val levelDb = (10 * log10(sum / frame.size + 1e-12)).toFloat().coerceAtLeast(FLOOR_DBFS)
        val durationMs = frame.size * 1000f / sampleRate

        roomNoise.add(sum / frame.size, durationMs)
        frames.addLast(Frame(durationMs, levelDb, frame.size, clipped))
        framesMs += durationMs
        while (framesMs > HISTORY_MS && frames.size > 1) framesMs -= frames.removeFirst().durationMs
    }

    /**
     * The loudest frame, in dBFS, over the last [windowMs] of audio. Null if nothing has been
     * heard yet, so callers can tell "unknown" from "very quiet".
     */
    @Synchronized
    fun peakDbfs(windowMs: Long): Float? {
        if (frames.isEmpty()) return null
        var peak = Float.NEGATIVE_INFINITY
        var covered = 0f
        for (i in frames.indices.reversed()) {
            val f = frames[i]
            peak = maxOf(peak, f.levelDb)
            covered += f.durationMs
            if (covered >= windowMs) break
        }
        return peak
    }

    /**
     * Recent sustained speech and the room before the phrase. Weight by time so both 10 ms
     * capture and 80 ms model frames work. The two windows do not overlap. No PCM is retained.
     */
    @Synchronized
    fun wakeLevels(): WakeLevels {
        val recent = mutableListOf<Frame>()
        val earlier = mutableListOf<Frame>()
        var age = 0f
        for (i in frames.indices.reversed()) {
            val frame = frames[i]
            if (age < 1440f) recent += frame
            if (age >= 1600f) earlier += frame
            age += frame.durationMs
        }
        fun sustained(window: List<Frame>, duration: Float): Float? {
            var covered = 0f
            for (frame in window.sortedByDescending { it.levelDb }) {
                covered += frame.durationMs
                if (covered >= duration) return frame.levelDb
            }
            return null
        }
        val history = earlier.sumOf { it.durationMs.toDouble() }.toFloat()
        return WakeLevels(
            sustained(recent, 160f) ?: peakDbfs(1440L),
            if (history >= 800f) roomNoise.floor(sustained(earlier, history / 2)) else null,
        )
    }

    /** Short, non-overlapping windows for a person starting to talk over TTS.
     * Require at least 150 ms of real energy, independent of the frame size.
     */
    @Synchronized
    fun onsetLevels(): WakeLevels {
        var age = 0f
        var background = 0f
        var power = 0.0
        val recent = mutableListOf<Frame>()
        for (i in frames.indices.reversed()) {
            val f = frames[i]
            if (age < 320f) recent += f
            if (age >= 400f) {
                background += f.durationMs
                power += Math.pow(10.0, f.levelDb / 10.0) * f.durationMs
            }
            age += f.durationMs
            if (age >= 1040f) break
        }
        if (background < 560f) return WakeLevels(null, null)
        val base = (10 * log10(power / background + 1e-12)).toFloat()
        var duration = 0f
        for (f in recent.sortedByDescending { it.levelDb }) {
            duration += f.durationMs
            if (duration >= 150f) return WakeLevels(f.levelDb, base)
        }
        return WakeLevels(null, null)
    }

    data class WakeLevels(val speech: Float?, val ambient: Float?) {
        val rise: Float? get() = if (speech != null && ambient != null) speech - ambient else null

        // A single knock cannot win the vote. Also discount steady sound, especially the
        // Portal's own speaker. Keep the original peak for calibration and reply volume.
        fun voteDbfs(playing: Boolean): Float? {
            val lift = rise ?: return speech
            val penalty = ((if (playing) 9f else 6f) - lift).coerceIn(0f, 9f)
            return speech?.minus(penalty)
        }

        fun foreground(attended: Boolean): Boolean =
            (rise ?: -100f) >= (if (attended) 6f else 15f) && (speech ?: -100f) >= -48f

        fun followUpMinimum(): Float =
            ((ambient ?: -100f) + 6f).coerceIn(SpeechOnsetDetector.MIN_LEVEL_DBFS, -28f)
    }

    /**
     * The share of samples, 0..1, at or within 1% of full scale over the last [windowMs] of audio.
     * Null if nothing has been heard yet.
     */
    @Synchronized
    fun clippedFraction(windowMs: Long): Float? {
        if (frames.isEmpty()) return null
        var samples = 0L
        var clipped = 0L
        var covered = 0f
        for (i in frames.indices.reversed()) {
            val f = frames[i]
            samples += f.samples
            clipped += f.clipped
            covered += f.durationMs
            if (covered >= windowMs) break
        }
        return if (samples == 0L) 0f else clipped.toFloat() / samples
    }

    @Synchronized
    fun reset() {
        roomNoise.reset()
        frames.clear()
        framesMs = 0f
    }

    companion object {
        /**
         * How much of the most recent audio is looked at for how loud a wake word was said. Covers
         * the phrase itself plus the time the engine takes to report it.
         */
        const val WAKE_WORD_WINDOW_MS = 2000L

        /** [rawDbfs] with this device's calibration [offsetDb] added; null if the level is unknown. */
        fun calibrated(rawDbfs: Float?, offsetDb: Float): Float? = rawDbfs?.plus(offsetDb)

        /** A sample this close to full scale (99%) counts as clipped. */
        const val CLIP_SAMPLE: Short = 32440

        /** Digital silence reads as this rather than minus infinity. */
        private const val FLOOR_DBFS = -100f

        private const val HISTORY_MS = 5_000f

    }
}
