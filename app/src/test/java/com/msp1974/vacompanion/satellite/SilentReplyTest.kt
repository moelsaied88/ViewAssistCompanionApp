package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SilentReplyTest {

    @Test
    fun aReplyIsSpokenWhenDoNotDisturbIsOff() {
        assertTrue(SilentReply.shouldSpeak(dndOn = false, silentRepliesInDnd = true, answersARequest = true))
    }

    @Test
    fun aReplyIsSilentInDoNotDisturb() {
        assertFalse(SilentReply.shouldSpeak(dndOn = true, silentRepliesInDnd = true, answersARequest = true))
    }

    @Test
    fun theSettingTurnsSilentRepliesOff() {
        assertTrue(SilentReply.shouldSpeak(dndOn = true, silentRepliesInDnd = false, answersARequest = true))
    }

    @Test
    fun anAnnouncementIsAlwaysSpoken() {
        assertTrue(SilentReply.shouldSpeak(dndOn = true, silentRepliesInDnd = true, answersARequest = false))
        assertTrue(SilentReply.shouldSpeak(dndOn = false, silentRepliesInDnd = true, answersARequest = false))
    }

    @Test
    fun readingTimeGrowsWithTheReplyBetweenItsLimits() {
        assertEquals(SilentReply.MIN_READ_MS, SilentReply.readingMs(null))
        assertEquals(SilentReply.MIN_READ_MS, SilentReply.readingMs(""))
        assertEquals(SilentReply.MIN_READ_MS, SilentReply.readingMs("Which one?"))
        // 50 characters at 60 ms each.
        assertEquals(3_000L, SilentReply.readingMs("x".repeat(50)))
        assertEquals(SilentReply.MAX_READ_MS, SilentReply.readingMs("x".repeat(500)))
    }

    @Test
    fun readingTimeIgnoresSpaceAroundTheReply() {
        assertEquals(SilentReply.readingMs("x".repeat(50)), SilentReply.readingMs("  " + "x".repeat(50) + "\n"))
    }
}
