package com.msp1974.vacompanion.device

/**
 * "Reply volume by distance": a spoken reply is played louder for someone far from the device and
 * softer for someone close, by up to a set share of its usual volume. Only the reply's own
 * playback is scaled; no device volume or Home Assistant setting changes.
 *
 * Pure logic: distances come from the size of the face the camera saw, and the hour is passed in.
 */
object ReplyVolume {

    /**
     * A face's height as a share of the picture's height, seen from 1 m. The face scales as
     * 1 / distance, so this gives a rough distance from a face's size. It is approximate: it varies
     * with the camera's field of view and the person, and the Portal's auto-framing zoom makes a
     * face look closer than it is.
     */
    const val FACE_HEIGHT_AT_1M = 0.19f

    /** Closer than this is "close": the softest the reply goes. */
    const val NEAR_M = 0.6f

    /** Further than this is "far": the loudest the reply goes. */
    const val FAR_M = 3.0f

    /** Distance estimates are kept within these bounds. */
    const val MIN_DISTANCE_M = 0.2f
    const val MAX_DISTANCE_M = 8f

    /** The largest range allowed: the reply never goes below half its usual volume or above 1.5x. */
    const val MAX_RANGE = 0.5f

    /** Night hours, device local time: from 9 PM up to 7 AM the reply is never made louder. */
    const val NIGHT_STARTS_HOUR = 21
    const val NIGHT_ENDS_HOUR = 7

    /** The reply's volume: [gain] times its usual volume, and the one wanted before any cap. */
    data class Choice(val gain: Float, val wanted: Float, val night: Boolean, val cappedAtFull: Boolean)

    /** A rough distance, in metres, to a face [faceHeight] (share of the picture's height) tall. */
    fun distanceFromFaceHeight(faceHeight: Float): Float? {
        if (faceHeight <= 0f || faceHeight.isNaN()) return null
        return (FACE_HEIGHT_AT_1M / faceHeight).coerceIn(MIN_DISTANCE_M, MAX_DISTANCE_M)
    }

    fun isNight(hour: Int): Boolean = hour >= NIGHT_STARTS_HOUR || hour < NIGHT_ENDS_HOUR

    /**
     * The reply's volume as a factor of its usual one, for someone [distanceM] away (null: nobody
     * seen, so the usual volume). [range] is the most it may change either way (0.25 = 25%);
     * [level] is the voice stream's volume as a share of its maximum (0..1). The reply goes from
     * (1 - range) at [NEAR_M] or closer to (1 + range) at [FAR_M] or further. It is never louder
     * than the maximum volume (level x gain at most 1), and never louder than usual at night
     * ([hour], 0..23, device local time).
     */
    fun choose(distanceM: Float?, range: Float, level: Float, hour: Int): Choice {
        val night = isNight(hour)
        val r = range.coerceIn(0f, MAX_RANGE)
        val wanted = if (distanceM == null || r == 0f) {
            1f
        } else {
            val t = ((distanceM - NEAR_M) / (FAR_M - NEAR_M)).coerceIn(0f, 1f)
            1f - r + 2f * r * t
        }
        var gain = wanted
        var cappedAtFull = false
        if (night) gain = gain.coerceAtMost(1f)
        if (gain > 1f) {
            // At most full volume. A stream already at full volume (or unknown) is never raised.
            val ceiling = if (level > 0f) (1f / level).coerceAtLeast(1f) else 1f
            if (gain > ceiling) {
                gain = ceiling
                cappedAtFull = true
            }
        }
        return Choice(gain, wanted, night, cappedAtFull)
    }
}

/**
 * The last face the camera saw, for the reply volume. Shared between the camera's analysis and the
 * voice player; holds only a size and a time, never the picture.
 */
object FacePresence {
    /** A face seen longer ago than this is too old to set a reply's volume by. */
    const val MAX_AGE_MS = 5000L

    @Volatile private var lastSeenMs = 0L
    @Volatile private var lastHeight = 0f

    /** The largest face in a picture, [faceHeight] (share of the picture's height), at [nowMs]. */
    fun record(nowMs: Long, faceHeight: Float) {
        lastHeight = faceHeight
        lastSeenMs = nowMs
    }

    /** The size of the face seen in the last [MAX_AGE_MS] before [nowMs], or null. */
    fun recentFaceHeight(nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Float? {
        val seen = lastSeenMs
        if (seen == 0L || nowMs - seen !in 0..maxAgeMs) return null
        return lastHeight
    }

    fun clear() {
        lastSeenMs = 0L
        lastHeight = 0f
    }
}
