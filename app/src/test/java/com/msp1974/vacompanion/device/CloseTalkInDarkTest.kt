package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CloseTalkInDarkTest {

    private val threshold = 0.6f
    private val minLevel = CloseTalkInDark.DEFAULT_MIN_LEVEL_DB.toFloat()
    private val dark = 1f
    private val loud = -28f

    private fun wake(score: Float = 0.55f, threshold: Float = this.threshold, level: Float? = loud, lux: Float? = dark, min: Float = minLevel) =
        CloseTalkInDark.isWake(score, threshold, level, lux, min)

    @Test
    fun darkLoudAndJustUnderTheThresholdIsAWake() {
        assertTrue(wake())
        assertTrue(wake(score = 0.5f))
        assertTrue(wake(score = 0.59f))
    }

    @Test
    fun onlyADarkRoomCounts() {
        assertTrue(wake(lux = 0f))
        assertTrue(wake(lux = CloseTalkInDark.DARK_MAX_LUX))
        assertFalse(wake(lux = CloseTalkInDark.DARK_MAX_LUX + 0.1f))
        assertFalse(wake(lux = 40f))
        // No reading is not darkness.
        assertFalse(wake(lux = null))
        assertFalse(wake(lux = Float.NaN))
        assertFalse(wake(lux = -1f))
    }

    @Test
    fun onlyAVeryLoudLevelCounts() {
        assertTrue(wake(level = minLevel))
        assertFalse(wake(level = minLevel - 0.1f))
        // A normal voice across the room, and an unknown level.
        assertFalse(wake(level = -40f))
        assertFalse(wake(level = null))
        assertFalse(wake(level = Float.NaN))
        // The setting moves the cutoff.
        assertTrue(wake(level = -40f, min = -42f))
        assertFalse(wake(level = -28f, min = -25f))
    }

    @Test
    fun onlyAScoreWithinTheMarginCounts() {
        assertFalse(wake(score = 0.49f))
        assertFalse(wake(score = 0.3f))
        // At the threshold it is an ordinary detection, not this.
        assertFalse(wake(score = 0.6f))
        assertFalse(wake(score = 0.9f))
        assertFalse(wake(score = Float.NaN))
        // A higher threshold moves the band with it.
        assertTrue(wake(score = 0.75f, threshold = 0.8f))
        assertFalse(wake(score = 0.69f, threshold = 0.8f))
    }

    @Test
    fun aLowThresholdDoesNotLetLowScoresIn() {
        assertEquals(CloseTalkInDark.MIN_SCORE, CloseTalkInDark.floor(0.55f), 0.001f)
        assertFalse(wake(score = 0.47f, threshold = 0.55f))
        assertTrue(wake(score = 0.52f, threshold = 0.55f))
        // With the threshold at or under the lowest score nothing is left to add.
        assertFalse(wake(score = 0.45f, threshold = 0.5f))
        assertFalse(wake(score = 0.35f, threshold = 0.4f))
    }

    @Test
    fun theBandIsNarrowerThanANearMiss() {
        assertTrue(CloseTalkInDark.SCORE_MARGIN < 0.2f)
        assertEquals(0.5f, CloseTalkInDark.floor(0.6f), 0.001f)
    }

    @Test
    fun theDefaultLevelIsAboveAVoiceAcrossTheRoomAndWithinTheSettingsBounds() {
        // A normal voice 3 m away, by the same rule whisper back uses, capped at 2 m: about -39 dB.
        assertTrue(minLevel > ReplyVolume.expectedLevelDb(3f) + 3f)
        assertTrue(CloseTalkInDark.DEFAULT_MIN_LEVEL_DB in CloseTalkInDark.MIN_LEVEL_SETTING_DB..CloseTalkInDark.MAX_LEVEL_SETTING_DB)
    }

    @Test
    fun ambientLightKeepsTheLastReading() {
        AmbientLight.clear()
        assertNull(AmbientLight.lux())
        assertFalse(CloseTalkInDark.isDark(AmbientLight.lux()))
        AmbientLight.record(120f)
        AmbientLight.record(0.5f)
        assertEquals(0.5f, AmbientLight.lux()!!, 0.001f)
        assertTrue(CloseTalkInDark.isDark(AmbientLight.lux()))
        AmbientLight.clear()
    }
}
