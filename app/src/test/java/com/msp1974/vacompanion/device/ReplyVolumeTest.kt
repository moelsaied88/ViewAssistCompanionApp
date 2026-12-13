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

    // Whisper back

    private val night = 23

    @Test
    fun aNormalVoiceGetsNoWhisper() {
        // Arm's length at the calibration's level, and a little either side of it.
        assertEquals(1f, ReplyVolume.whisperFactor(-30f, 0.7f, false), eps)
        assertEquals(1f, ReplyVolume.whisperFactor(-35f, 0.7f, false), eps)
        assertEquals(1f, ReplyVolume.whisperFactor(-20f, 0.7f, false), eps)
        // Unknown level.
        assertEquals(1f, ReplyVolume.whisperFactor(null, 0.7f, true), eps)
        assertEquals(1f, ReplyVolume.whisperFactor(Float.NaN, 0.7f, true), eps)
    }

    @Test
    fun aSoftVoiceUpCloseGetsASofterReply() {
        // 10 dB under a normal voice at that distance: halfway down.
        assertEquals(0.75f, ReplyVolume.whisperFactor(-40f, 0.7f, false), eps)
        // 14 dB under or more: the softest.
        assertEquals(ReplyVolume.WHISPER_MIN_FACTOR, ReplyVolume.whisperFactor(-44f, 0.7f, false), eps)
        assertEquals(ReplyVolume.WHISPER_MIN_FACTOR, ReplyVolume.whisperFactor(-60f, 0.7f, false), eps)
    }

    @Test
    fun aFarNormalVoiceIsQuietButNotAWhisper() {
        // -39 dB is a normal voice from 2 m, yet 9 dB under normal at arm's length.
        assertEquals(1f, ReplyVolume.whisperFactor(-39f, 2f, false), eps)
        assertTrue(ReplyVolume.whisperFactor(-39f, 0.7f, false) < 1f)
        // Beyond 2 m no further drop is expected, so a far voice needs to be softer still.
        assertEquals(ReplyVolume.expectedLevelDb(2f), ReplyVolume.expectedLevelDb(6f), eps)
        assertEquals(1f, ReplyVolume.whisperFactor(-44f, 6f, false), eps)
        // Very close, a normal voice is louder, so -33 dB there is already soft.
        assertEquals(-30f, ReplyVolume.expectedLevelDb(0.7f), eps)
        assertTrue(ReplyVolume.expectedLevelDb(0.3f) > -23f)
        assertTrue(ReplyVolume.whisperFactor(-33f, 0.3f, false) < 1f)
    }

    @Test
    fun withNobodySeenOnlyNightWhispersAndOnlyALittle() {
        // By day a quiet level with no face may just be someone far away.
        assertEquals(1f, ReplyVolume.whisperFactor(-50f, null, false), eps)
        // At night the level alone counts, but the drop is capped.
        assertEquals(ReplyVolume.WHISPER_MIN_FACTOR_NO_DISTANCE, ReplyVolume.whisperFactor(-50f, null, true), eps)
        assertEquals(0.875f, ReplyVolume.whisperFactor(-40f, null, true), eps)
        assertEquals(1f, ReplyVolume.whisperFactor(-34f, null, true), eps)
        // A face seen at night is used as by day.
        assertEquals(ReplyVolume.WHISPER_MIN_FACTOR, ReplyVolume.whisperFactor(-50f, 0.7f, true), eps)
    }

    @Test
    fun whisperOnlyEverLowersTheReply() {
        for (level in listOf(-80f, -50f, -40f, -30f, -10f, 0f)) {
            for (d in listOf<Float?>(null, 0.2f, 0.7f, 3f, 8f)) {
                for (n in listOf(false, true)) {
                    val f = ReplyVolume.whisperFactor(level, d, n)
                    assertTrue(f <= 1f && f >= ReplyVolume.WHISPER_MIN_FACTOR)
                }
            }
        }
        // A factor over 1 passed to choose counts as 1.
        assertEquals(1f, ReplyVolume.choose(null, 0.25f, 0.5f, day, 1.5f).gain, eps)
        assertEquals(1.25f, ReplyVolume.choose(6f, 0.25f, 0.5f, day, 2f).gain, eps)
        assertEquals(1f, ReplyVolume.choose(null, 0.25f, 0.5f, day, Float.NaN).gain, eps)
    }

    @Test
    fun whisperCombinesWithDistanceAndNight() {
        // Default: unchanged.
        assertEquals(ReplyVolume.choose(1.2f, 0.25f, 0.5f, day), ReplyVolume.choose(1.2f, 0.25f, 0.5f, day, 1f))
        // Nobody seen: the whisper alone.
        val alone = ReplyVolume.choose(null, 0.25f, 0.5f, night, 0.75f)
        assertEquals(0.75f, alone.gain, eps)
        assertEquals(0.75f, alone.whisper, eps)
        // Works with the distance rule off (range 0).
        assertEquals(0.5f, ReplyVolume.choose(null, 0f, 0.5f, day, 0.5f).gain, eps)
        // Far by day would be louder; the whisper lowers that.
        assertEquals(0.625f, ReplyVolume.choose(6f, 0.25f, 0.5f, day, 0.5f).gain, eps)
        // Far at night is capped at the usual volume first, then lowered.
        assertEquals(0.5f, ReplyVolume.choose(6f, 0.25f, 0.5f, night, 0.5f).gain, eps)
        // Close: on top of the softer reply.
        assertEquals(0.5625f, ReplyVolume.choose(0.4f, 0.25f, 0.5f, day, 0.75f).gain, eps)
    }

    @Test
    fun whisperDoesNotTakeTheReplyUnderTheFloor() {
        // Close with the widest range is already half; a full whisper would make it a quarter.
        assertEquals(ReplyVolume.WHISPER_FLOOR_GAIN, ReplyVolume.choose(0.4f, 0.5f, 0.5f, day, 0.5f).gain, eps)
        // The floor never raises a reply.
        assertEquals(0.5f, ReplyVolume.choose(0.4f, 0.5f, 0.5f, day, 1f).gain, eps)
    }

    @Test
    fun wakeVoiceIsForgottenWhenOld() {
        WakeVoice.clear()
        assertNull(WakeVoice.recent(1_000L))
        WakeVoice.record(10_000L, -41f, 0.5f)
        val heard = WakeVoice.recent(12_000L)!!
        assertEquals(-41f, heard.levelDb, eps)
        assertEquals(0.5f, heard.distanceM!!, eps)
        assertNull(WakeVoice.recent(10_000L + WakeVoice.MAX_AGE_MS + 1))
        assertNull(WakeVoice.recent(9_000L))
        WakeVoice.record(20_000L, -30f, null)
        assertNull(WakeVoice.recent(21_000L)!!.distanceM)
        WakeVoice.clear()
        assertNull(WakeVoice.recent(21_000L))
    }
}
