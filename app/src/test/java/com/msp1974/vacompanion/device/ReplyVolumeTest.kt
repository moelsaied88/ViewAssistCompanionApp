package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ReplyVolumeTest {

    private val day = 12
    private val eps = 0.001f

    @Test
    fun distanceComesFromTheFacesSize() {
        assertEquals(1f, ReplyVolume.distanceFromFaceHeight(0.19f)!!, eps)
        assertEquals(2f, ReplyVolume.distanceFromFaceHeight(0.095f)!!, eps)
        assertEquals(0.5f, ReplyVolume.distanceFromFaceHeight(0.38f)!!, eps)
        // Kept within bounds, and nothing for no face.
        assertEquals(ReplyVolume.MIN_DISTANCE_M, ReplyVolume.distanceFromFaceHeight(1f)!!, eps)
        assertEquals(ReplyVolume.MAX_DISTANCE_M, ReplyVolume.distanceFromFaceHeight(0.001f)!!, eps)
        assertNull(ReplyVolume.distanceFromFaceHeight(0f))
    }

    @Test
    fun closeIsSofterAndFarIsLouderWithinTheRange() {
        assertEquals(0.75f, ReplyVolume.choose(0.4f, 0.25f, 0.5f, day).gain, eps)
        assertEquals(0.75f, ReplyVolume.choose(ReplyVolume.NEAR_M, 0.25f, 0.5f, day).gain, eps)
        assertEquals(1f, ReplyVolume.choose(1.8f, 0.25f, 0.5f, day).gain, eps)
        assertEquals(1.25f, ReplyVolume.choose(ReplyVolume.FAR_M, 0.25f, 0.5f, day).gain, eps)
        assertEquals(1.25f, ReplyVolume.choose(6f, 0.25f, 0.5f, day).gain, eps)
        val mid = ReplyVolume.choose(1.2f, 0.25f, 0.5f, day).gain
        assertTrue(mid > 0.75f && mid < 1f)
    }

    @Test
    fun nobodySeenOrNoRangeKeepsTheUsualVolume() {
        assertEquals(1f, ReplyVolume.choose(null, 0.25f, 0.5f, day).gain, eps)
        assertEquals(1f, ReplyVolume.choose(5f, 0f, 0.5f, day).gain, eps)
    }

    @Test
    fun theRangeIsLimited() {
        assertEquals(0.5f, ReplyVolume.choose(0.3f, 0.9f, 0.2f, day).gain, eps)
        assertEquals(1f, ReplyVolume.choose(0.3f, -0.3f, 0.2f, day).gain, eps)
    }

    @Test
    fun neverAboveFullVolume() {
        // At 90% the reply can only go up to 100%.
        val choice = ReplyVolume.choose(5f, 0.25f, 0.9f, day)
        assertEquals(1f / 0.9f, choice.gain, eps)
        assertEquals(1.25f, choice.wanted, eps)
        assertTrue(choice.cappedAtFull)
        // Already at full volume, or unknown: never louder.
        assertEquals(1f, ReplyVolume.choose(5f, 0.25f, 1f, day).gain, eps)
        assertEquals(1f, ReplyVolume.choose(5f, 0.25f, 0f, day).gain, eps)
        // Softer is still allowed.
        assertEquals(0.75f, ReplyVolume.choose(0.3f, 0.25f, 1f, day).gain, eps)
    }

    @Test
    fun neverLouderAtNight() {
        for (hour in listOf(21, 22, 23, 0, 3, 6)) {
            val far = ReplyVolume.choose(5f, 0.25f, 0.5f, hour)
            assertTrue(far.night)
            assertEquals(1f, far.gain, eps)
            // Softer for someone close still applies.
            assertEquals(0.75f, ReplyVolume.choose(0.3f, 0.25f, 0.5f, hour).gain, eps)
        }
        for (hour in listOf(7, 12, 20)) {
            assertFalse(ReplyVolume.isNight(hour))
            assertEquals(1.25f, ReplyVolume.choose(5f, 0.25f, 0.5f, hour).gain, eps)
        }
    }

    @Test
    fun aFaceIsRememberedForFiveSeconds() {
        FacePresence.clear()
        assertNull(FacePresence.recentFaceHeight(1000))
        FacePresence.record(1000, 0.2f)
        assertEquals(0.2f, FacePresence.recentFaceHeight(6000)!!, eps)
        assertNull(FacePresence.recentFaceHeight(6001))
        FacePresence.clear()
        assertNull(FacePresence.recentFaceHeight(1000))
    }
}
