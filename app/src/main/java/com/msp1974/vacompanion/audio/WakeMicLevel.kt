package com.msp1974.vacompanion.audio

/**
 * How loud one wake word reached this device, for the "Wake mic level" sensor in Home Assistant.
 *
 * [levelDbfs] is the headline: the loudest 80 ms frame of the wake word as the wake word engine and
 * Home Assistant received it, i.e. after WebRTC's gain control and the `mic_gain` setting. Unlike the
 * raw level used to pick who answers, it moves dB for dB with `mic_gain`, so Home Assistant can nudge
 * `mic_gain` until it sits near a target and see the result on the next wake word.
 *
 * [rawDbfs] and [calibratedDb] are the level arbitration compares (before any processing, plus the
 * calibration offset); `mic_gain` doesn't change them.
 */
data class WakeMicLevel(
    /** After gain control and `mic_gain`, dBFS. */
    val levelDbfs: Float,
    /** Share of samples (0..100) clipped after `mic_gain`; a high gain shows up here first. */
    val clippedPercent: Float,
    /** Before any processing, dBFS; null if unknown. */
    val rawDbfs: Float?,
    /** [rawDbfs] plus this device's calibration offset, as sent to arbitration. */
    val calibratedDb: Float?,
    /** The `mic_gain` setting in force, dB. */
    val micGainDb: Int,
    val score: Float,
    val threshold: Float,
    val wakeWord: String,
) {
    companion object {
        /**
         * The reading for a wake word just heard, from the two level monitors over the wake word
         * window. Null if nothing has come out of the microphone's processing yet.
         */
        fun measure(
            output: MicLevelMonitor,
            raw: MicLevelMonitor,
            calibrationOffsetDb: Float,
            micGainDb: Int,
            score: Float,
            threshold: Float,
            wakeWord: String,
            windowMs: Long = MicLevelMonitor.WAKE_WORD_WINDOW_MS,
        ): WakeMicLevel? {
            val level = output.peakDbfs(windowMs) ?: return null
            val rawDbfs = raw.peakDbfs(windowMs)
            return WakeMicLevel(
                levelDbfs = level.round1(),
                clippedPercent = ((output.clippedFraction(windowMs) ?: 0f) * 100f).round2(),
                rawDbfs = rawDbfs?.round1(),
                calibratedDb = MicLevelMonitor.calibrated(rawDbfs, calibrationOffsetDb)?.round1(),
                micGainDb = micGainDb,
                score = score.round2(),
                threshold = threshold.round2(),
                wakeWord = wakeWord,
            )
        }

        private fun Float.round1() = Math.round(this * 10f) / 10f
        private fun Float.round2() = Math.round(this * 100f) / 100f
    }
}
