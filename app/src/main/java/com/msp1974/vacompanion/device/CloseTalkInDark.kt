package com.msp1974.vacompanion.device

/**
 * "Close talk in the dark": in a dark room the camera sees no face, so look to talk can't lower the
 * wake word threshold for someone speaking quietly right next to the device. Instead, a wake word
 * score that only just missed the threshold counts as a detection when the room is dark and the
 * sound was as loud as only someone very close makes it.
 *
 * All three must hold, each on its own a weak sign: darkness, a calibrated level well above what a
 * voice across the room reaches, and a score within a small margin of the threshold. The detection
 * then goes through arbitration like any other, so a device that heard it louder still wins.
 *
 * Pure logic: the caller passes the readings.
 */
object CloseTalkInDark {

    /**
     * At or under this many lux the room is dark: no lamp on. A dark bedroom reads 0 to 2 lux, a
     * night light a few, a dim lamp 20 or more.
     */
    const val DARK_MAX_LUX = 5f

    /**
     * The default lowest calibrated level, in dB. Calibration puts a normal voice at arm's length at
     * -30 dB (WakeLevelCalibration.REFERENCE_DBFS), so a normal voice across a room (3 m) is about
     * -40 dB and a soft voice a foot away about -33 dB. -34 dB is clear of the first by more than
     * the calibration's accuracy (3 dB) and still reached by the second.
     */
    const val DEFAULT_MIN_LEVEL_DB = -34

    /** The bounds of the level setting. */
    const val MIN_LEVEL_SETTING_DB = -45
    const val MAX_LEVEL_SETTING_DB = -15

    /** How far under the threshold the score may be: half the near miss margin. */
    const val SCORE_MARGIN = 0.1f

    /** No score under this counts, however low the threshold. */
    const val MIN_SCORE = 0.5f

    /** The lowest score that counts for [threshold]. */
    fun floor(threshold: Float): Float = maxOf(threshold - SCORE_MARGIN, MIN_SCORE)

    /** Whether [lux] is a dark room. Unknown (null, no light sensor) is not dark. */
    fun isDark(lux: Float?): Boolean = lux != null && !lux.isNaN() && lux >= 0f && lux <= DARK_MAX_LUX

    /**
     * Whether a [score] under [threshold] counts as the wake word: [lux] is the room's light,
     * [levelDb] the calibrated mic level of the sound (null: unknown or not calibrated, so never)
     * and [minLevelDb] the level setting.
     */
    fun isWake(score: Float, threshold: Float, levelDb: Float?, lux: Float?, minLevelDb: Float): Boolean {
        if (score.isNaN() || score >= threshold || score < floor(threshold)) return false
        if (levelDb == null || levelDb.isNaN() || levelDb < minLevelDb) return false
        return isDark(lux)
    }
}

/**
 * The room's light as the light sensor last read it, for [CloseTalkInDark]. The sensor reports only
 * when the light changes, so a reading stays good until the next one.
 */
object AmbientLight {
    @Volatile private var lastLux: Float? = null

    fun record(lux: Float) {
        lastLux = lux
    }

    /** The last reading in lux, or null if the sensor has given none. */
    fun lux(): Float? = lastLux

    fun clear() {
        lastLux = null
    }
}
