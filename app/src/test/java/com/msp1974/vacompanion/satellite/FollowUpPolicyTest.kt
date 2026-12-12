package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpPolicyTest {

    private fun qualifies(
        answersARequest: Boolean = true,
        playedToEnd: Boolean = true,
        stoppedEarly: Boolean = false,
        replyMs: Long = 2000,
        replyPeak: Int = 12000,
        replyText: String? = "The oven is at 180 degrees.",
    ) = FollowUpPolicy.replyQualifies(answersARequest, playedToEnd, stoppedEarly, replyMs, replyPeak, replyText)

    @Test
    fun aSpokenReplyPlayedToTheEndQualifies() = assertTrue(qualifies())

    @Test
    fun aReplyWithoutTextStillQualifies() = assertTrue(qualifies(replyText = null))

    @Test
    fun announcementsAndOtherAudioDoNot() = assertFalse(qualifies(answersARequest = false))

    @Test
    fun aReplyStoppedEarlyDoesNot() {
        assertFalse(qualifies(stoppedEarly = true))
        assertFalse(qualifies(playedToEnd = false))
    }

    @Test
    fun anEmptyOrSilentReplyDoesNot() {
        assertFalse(qualifies(replyMs = 0))
        assertFalse(qualifies(replyMs = 200))
        assertFalse(qualifies(replyPeak = 10))
        assertFalse(qualifies(replyText = " "))
    }

    @Test
    fun theWindowOpensOnlyWhenOnAndUnderTheCap() {
        assertTrue(FollowUpPolicy.shouldOpen(5, 0, true))
        assertTrue(FollowUpPolicy.shouldOpen(5, 2, true))
        assertFalse(FollowUpPolicy.shouldOpen(5, 3, true))
        assertFalse(FollowUpPolicy.shouldOpen(0, 0, true))
        assertFalse(FollowUpPolicy.shouldOpen(5, 0, false))
    }

    @Test
    fun peakReadsLittleEndianSixteenBitSamples() {
        assertEquals(0, FollowUpPolicy.peak16(ByteArray(8)))
        // 0x1234, then -0x2000 (0xE000).
        assertEquals(0x2000, FollowUpPolicy.peak16(byteArrayOf(0x34, 0x12, 0x00, 0xE0.toByte())))
        // An odd trailing byte is ignored.
        assertEquals(1, FollowUpPolicy.peak16(byteArrayOf(0x01, 0x00, 0x7F)))
    }
}
