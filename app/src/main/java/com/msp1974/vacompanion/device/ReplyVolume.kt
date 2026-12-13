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
    data class Choice(
        val gain: Float,
        val wanted: Float,
        val night: Boolean,
        val cappedAtFull: Boolean,
        /** The whisper factor applied (1: none), see [whisperFactor]. */
        val whisper: Float = 1f,
    )

    /**
     * "Whisper back": the calibrated level of a normal voice at [REFERENCE_DISTANCE_M], which is
     * what the microphone calibration sets (WakeLevelCalibration.REFERENCE_DBFS, at arm's length).
     */
    const val REFERENCE_LEVEL_DB = -30f
    const val REFERENCE_DISTANCE_M = 0.7f

    /**
     * The distances between which a voice is taken to fall off as 1 / distance. Closer than the
     * first a face's size says little; beyond the second a room's echo keeps the level up, so a
     * far voice is not expected to be quieter than at [WHISPER_MAX_DISTANCE_M].
     */
    const val WHISPER_MIN_DISTANCE_M = 0.3f
    const val WHISPER_MAX_DISTANCE_M = 2f

    /**
     * How much softer than a normal voice (in dB) the wake word must be for the reply to start
     * getting softer, and by when it is at its softest. Under 6 dB is within how much normal voices
     * and the calibration (3 dB) vary; a soft voice is about 10 dB under a normal one.
     */
    const val WHISPER_STARTS_DB = 6f
    const val WHISPER_FULL_DB = 14f

    /** The softest whisper back: half the volume when the distance is known. */
    const val WHISPER_MIN_FACTOR = 0.5f

    /**
     * The softest when the distance is not known (night, no face): a quiet level may then be a
     * normal voice from across the room, so the reply drops by a quarter at most.
     */
    const val WHISPER_MIN_FACTOR_NO_DISTANCE = 0.75f

    /** A whisper back never takes the reply under this share of its usual volume. */
    const val WHISPER_FLOOR_GAIN = 0.3f

    /** The calibrated level, in dB, a normal voice [distanceM] away is expected to have. */
    fun expectedLevelDb(distanceM: Float): Float {
        val d = distanceM.coerceIn(WHISPER_MIN_DISTANCE_M, WHISPER_MAX_DISTANCE_M)
        return REFERENCE_LEVEL_DB - 20f * kotlin.math.log10(d / REFERENCE_DISTANCE_M)
    }

    /**
     * "Whisper back": what to multiply the reply's volume by (1 or less, never more) for a wake word
     * said at [wakeLevelDb] (calibrated; null: unknown, so 1) by someone [wakeDistanceM] away then.
     *
     * A quiet level alone doesn't say the voice was soft: a normal voice from far away is quiet too.
     * So with a distance the level is compared with a normal voice's at that distance. Without one
     * (null: no face seen) nothing changes by day; at [night], when the camera sees nobody in the
     * dark and the person is usually near, the level is compared with a normal voice's at arm's
     * length, but the reply drops by no more than [WHISPER_MIN_FACTOR_NO_DISTANCE] allows.
     */
    fun whisperFactor(wakeLevelDb: Float?, wakeDistanceM: Float?, night: Boolean): Float {
        if (wakeLevelDb == null || wakeLevelDb.isNaN()) return 1f
        val expected: Float
        val softest: Float
        if (wakeDistanceM != null && !wakeDistanceM.isNaN()) {
            expected = expectedLevelDb(wakeDistanceM)
            softest = WHISPER_MIN_FACTOR
        } else if (night) {
            expected = REFERENCE_LEVEL_DB
            softest = WHISPER_MIN_FACTOR_NO_DISTANCE
        } else {
            return 1f
        }
        val softerDb = expected - wakeLevelDb
        val t = ((softerDb - WHISPER_STARTS_DB) / (WHISPER_FULL_DB - WHISPER_STARTS_DB)).coerceIn(0f, 1f)
        return 1f - (1f - softest) * t
    }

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
     *
     * [whisper] (see [whisperFactor]) multiplies the result and only ever lowers it: a value over 1
     * counts as 1. It doesn't take the reply under [WHISPER_FLOOR_GAIN] of its usual volume.
     */
    fun choose(distanceM: Float?, range: Float, level: Float, hour: Int, whisper: Float = 1f): Choice {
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
        val w = if (whisper.isNaN()) 1f else whisper.coerceIn(0f, 1f)
        if (w < 1f) gain = minOf(gain, maxOf(gain * w, WHISPER_FLOOR_GAIN))
        return Choice(gain, wanted, night, cappedAtFull, w)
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

/**
 * How the wake word that started the request was said, for "whisper back": its calibrated level and
 * how far away the face seen then was. Shared between the satellite and the voice player; holds
 * only two numbers and a time.
 */
object WakeVoice {
    /** A wake word longer ago than this isn't the one the reply answers. */
    const val MAX_AGE_MS = 30_000L

    class Heard(val levelDb: Float, val distanceM: Float?)

    @Volatile private var heardMs = 0L
    @Volatile private var heard: Heard? = null

    /** The wake word was said at [levelDb] (calibrated) by someone [distanceM] away (null: nobody seen), at [nowMs]. */
    fun record(nowMs: Long, levelDb: Float, distanceM: Float?) {
        heard = Heard(levelDb, distanceM)
        heardMs = nowMs
    }

    /** The wake word heard in the last [maxAgeMs] before [nowMs], or null. */
    fun recent(nowMs: Long, maxAgeMs: Long = MAX_AGE_MS): Heard? {
        val h = heard ?: return null
        if (nowMs - heardMs !in 0..maxAgeMs) return null
        return h
    }

    fun clear() {
        heard = null
        heardMs = 0L
    }
}
