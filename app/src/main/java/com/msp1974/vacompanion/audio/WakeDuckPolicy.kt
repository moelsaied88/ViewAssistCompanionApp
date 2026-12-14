package com.msp1974.vacompanion.audio

/** Which wake word detections may turn the music down (see [LocalWakeDuck]). Pure, for tests. */
object WakeDuckPolicy {
    const val MANUAL_WAKE_ID = "manual_wake"

    /**
     * Whether a wake word detection may duck the music: a spoken wake word (not a manual wake from
     * Home Assistant) whose [score] reaches the device's usual [threshold]. One that only got
     * through because "look to talk" lowered the threshold (the camera seeing a face) doesn't, so
     * neither the camera nor plain talk can turn the music down.
     */
    fun isConfirmedWake(wakeWordId: String, score: Float, threshold: Float): Boolean =
        wakeWordId != MANUAL_WAKE_ID && score >= threshold
}
