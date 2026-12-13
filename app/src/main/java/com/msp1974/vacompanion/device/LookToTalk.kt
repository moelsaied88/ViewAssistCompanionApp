package com.msp1974.vacompanion.device

/**
 * "Look to talk": while someone has been looking at the device in the last [holdMs], the wake word
 * threshold is lowered, so a quieter or less clear wake word still counts. The usual threshold is
 * back as soon as nobody has been seen looking for [holdMs].
 *
 * Pure logic, with no clock of its own: the caller says when a face looking at the device was seen
 * ([onFaceSeen]) and asks on every camera frame what the threshold should be ([update]).
 */
class LookToTalk(private val holdMs: Long = DEFAULT_HOLD_MS) {

    companion object {
        const val DEFAULT_HOLD_MS = 2000L

        /** A face turned further than this to either side isn't looking at the device. */
        const val MAX_YAW_DEGREES = 30f

        /**
         * A face smaller than this share of the picture's height is too far away to count: about 1 m
         * (3 ft), see [ReplyVolume.distanceFromFaceHeight]. Someone across the room looking toward a
         * Portal is usually talking to another one nearer them, so only a close face lowers the bar.
         */
        const val MIN_FACE_HEIGHT = ReplyVolume.FACE_HEIGHT_AT_1M

        /** Whether a face of this size and turn is someone looking at the device. */
        fun isLooking(faceHeight: Float, yawDegrees: Float): Boolean =
            faceHeight >= MIN_FACE_HEIGHT && kotlin.math.abs(yawDegrees) <= MAX_YAW_DEGREES
    }

    /** A change of threshold to make: [lowered] in force, or the usual one when it is null. */
    data class Change(val lowered: Float?)

    private var lastFaceMs: Long? = null

    /** The lowered threshold in force, or null while the usual one is. */
    var lowered: Float? = null
        private set

    // For the stats line: how long the threshold was lowered since the last [takeLoweredMs].
    private var loweredSinceMs = 0L
    private var loweredTotalMs = 0L

    fun onFaceSeen(nowMs: Long) {
        lastFaceMs = nowMs
    }

    /**
     * The threshold for [nowMs]: [low] while a face was seen in the last [holdMs], else the usual
     * one. Returns the change to make, or null when it stays as it is. Nothing is lowered while
     * [enabled] is false or [paused] is true (a reply is playing, when barge-in has its own
     * threshold), or when [low] isn't below [usual].
     */
    fun update(nowMs: Long, enabled: Boolean, usual: Float, low: Float, paused: Boolean = false): Change? {
        val seen = lastFaceMs?.let { nowMs - it in 0..holdMs } == true
        val wanted = if (enabled && !paused && seen && low < usual) low else null
        if (wanted == lowered) return null
        if (lowered != null) loweredTotalMs += nowMs - loweredSinceMs
        if (wanted != null) loweredSinceMs = nowMs
        lowered = wanted
        return Change(wanted)
    }

    /** Forgets the face: the camera has stopped. Returns the change to make, if any. */
    fun reset(nowMs: Long): Change? {
        lastFaceMs = null
        if (lowered == null) return null
        loweredTotalMs += nowMs - loweredSinceMs
        lowered = null
        return Change(null)
    }

    /** How long the threshold was lowered since the last call, for the stats line. */
    fun takeLoweredMs(nowMs: Long): Long {
        var total = loweredTotalMs
        if (lowered != null) {
            total += nowMs - loweredSinceMs
            loweredSinceMs = nowMs
        }
        loweredTotalMs = 0L
        return total
    }
}
