package com.msp1974.vacompanion.satellite

/**
 * Whether Home Assistant should double-check a wake word this device detected, which means the
 * wake word's own audio (the pre-roll) is sent with the request. The check catches false wakes
 * (TV talk), but it adds about 2 s before Jarvis is ready, so a detection this device is sure of
 * skips it: the request then starts with the audio from the detection on, and Home Assistant gets
 * no wake word audio to check.
 *
 * Sure means someone close is looking at the device (look to talk sees a face within about a
 * metre), or the score cleared the usual threshold by [SURE_MARGIN]. Borderline detections, near
 * misses and anything heard with the setting off are always checked. Pure logic.
 */
object WakeCheckPolicy {

    /** How far over the usual threshold a score must be for this device to be sure on its own. */
    const val SURE_MARGIN = 0.07f

    fun needsCheck(
        skipWhenSure: Boolean,
        score: Float,
        usualThreshold: Float,
        closeFaceLooking: Boolean,
        nearMiss: Boolean = false,
    ): Boolean {
        if (!skipWhenSure || nearMiss) return true
        if (closeFaceLooking) return false
        return score < usualThreshold + SURE_MARGIN
    }
}
