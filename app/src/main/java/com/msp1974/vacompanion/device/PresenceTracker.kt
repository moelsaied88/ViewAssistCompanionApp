package com.msp1974.vacompanion.device

/**
 * Whether someone is in front of the device: a face was seen, or something large moved close to
 * the camera, in the last [holdMs]. Used to wake the screen when someone comes up to the device
 * ("wake on approach") and reported to Home Assistant.
 *
 * Pure logic: the caller passes the time with each camera result.
 */
class PresenceTracker(private val holdMs: Long = DEFAULT_HOLD_MS) {

    companion object {
        const val DEFAULT_HOLD_MS = 5000L

        /**
         * Motion counts as someone coming up to the device when its largest area covers at least
         * this share of the picture...
         */
        const val MIN_APPROACH_AREA = 0.2f

        /** ...but not more than this: then the whole picture changed (exposure, auto-framing). */
        const val MAX_APPROACH_AREA = 0.8f

        /** Motion that large must be seen in this many results in a row, so a flicker doesn't count. */
        const val APPROACH_RESULTS = 2
    }

    /** Why presence was last seen, for the log. */
    enum class Cause { FACE, MOTION }

    var present = false
        private set

    var cause: Cause? = null
        private set

    private var lastSeenMs: Long? = null
    private var largeMotionRun = 0

    /** A face was seen. Returns true when that makes someone present who wasn't. */
    fun onFace(nowMs: Long): Boolean = seen(nowMs, Cause.FACE)

    /**
     * A motion result: [largestArea] is the share of the picture its largest moving area covers.
     * Returns true when that makes someone present who wasn't.
     */
    fun onMotion(nowMs: Long, largestArea: Float): Boolean {
        if (largestArea >= MIN_APPROACH_AREA && largestArea <= MAX_APPROACH_AREA) {
            largeMotionRun++
            if (largeMotionRun >= APPROACH_RESULTS) return seen(nowMs, Cause.MOTION)
        } else {
            largeMotionRun = 0
        }
        return false
    }

    /** Returns true when nobody has been seen for [holdMs], so someone present no longer is. */
    fun update(nowMs: Long): Boolean {
        if (!present) return false
        val last = lastSeenMs ?: return false
        if (nowMs - last <= holdMs) return false
        present = false
        return true
    }

    /** Forgets everything: the camera has stopped. Returns true when someone was present. */
    fun reset(): Boolean {
        val was = present
        present = false
        cause = null
        lastSeenMs = null
        largeMotionRun = 0
        return was
    }

    private fun seen(nowMs: Long, why: Cause): Boolean {
        lastSeenMs = nowMs
        cause = why
        if (present) return false
        present = true
        return true
    }
}
