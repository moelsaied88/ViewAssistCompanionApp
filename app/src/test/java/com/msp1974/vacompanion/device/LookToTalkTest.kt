package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LookToTalkTest {

    private val usual = 0.85f
    private val low = 0.65f

    @Test
    fun aFaceLowersTheThresholdAtOnce() {
        val look = LookToTalk()
        assertNull(look.update(0, enabled = true, usual = usual, low = low))
        look.onFaceSeen(100)
        assertEquals(LookToTalk.Change(low), look.update(100, true, usual, low))
        assertEquals(low, look.lowered)
        // Nothing more to change while it stays lowered.
        assertNull(look.update(150, true, usual, low))
    }

    @Test
    fun theThresholdIsRestoredTwoSecondsAfterTheLastFace() {
        val look = LookToTalk()
        look.onFaceSeen(1000)
        look.update(1000, true, usual, low)
        look.onFaceSeen(1500)
        assertNull(look.update(3400, true, usual, low))
        assertNull(look.update(3500, true, usual, low))
        assertEquals(LookToTalk.Change(null), look.update(3501, true, usual, low))
        assertNull(look.lowered)
    }

    @Test
    fun aFaceKeepsItLoweredAsLongAsItIsSeen() {
        val look = LookToTalk()
        var changes = 0
        for (t in 0L..10_000L step 250) {
            look.onFaceSeen(t)
            if (look.update(t, true, usual, low) != null) changes++
        }
        assertEquals(1, changes)
        assertEquals(low, look.lowered)
    }

    @Test
    fun nothingIsLoweredWhenOffPausedOrNotLower() {
        val look = LookToTalk()
        look.onFaceSeen(0)
        assertNull(look.update(0, enabled = false, usual = usual, low = low))
        assertNull(look.update(0, enabled = true, usual = usual, low = low, paused = true))
        assertNull(look.update(0, enabled = true, usual = 0.6f, low = 0.65f))
        assertNull(look.update(0, enabled = true, usual = 0.65f, low = 0.65f))
    }

    @Test
    fun turningItOffOrPausingRestoresAtOnce() {
        val look = LookToTalk()
        look.onFaceSeen(0)
        look.update(0, true, usual, low)
        assertEquals(LookToTalk.Change(null), look.update(10, true, usual, low, paused = true))
        assertEquals(LookToTalk.Change(low), look.update(20, true, usual, low))
        assertEquals(LookToTalk.Change(null), look.update(30, false, usual, low))
    }

    @Test
    fun aNewLowThresholdApplies() {
        val look = LookToTalk()
        look.onFaceSeen(0)
        look.update(0, true, usual, low)
        assertEquals(LookToTalk.Change(0.7f), look.update(10, true, usual, 0.7f))
    }

    @Test
    fun resetRestoresAndForgetsTheFace() {
        val look = LookToTalk()
        look.onFaceSeen(0)
        look.update(0, true, usual, low)
        assertEquals(LookToTalk.Change(null), look.reset(100))
        assertNull(look.reset(200))
        assertNull(look.update(300, true, usual, low))
    }

    @Test
    fun timeLoweredIsCountedForTheStats() {
        val look = LookToTalk()
        look.onFaceSeen(1000)
        look.update(1000, true, usual, low)
        look.update(4000, true, usual, low) // Restored: the face was last seen at 1000.
        assertEquals(3000L, look.takeLoweredMs(10_000))
        look.onFaceSeen(10_000)
        look.update(10_000, true, usual, low)
        assertEquals(1500L, look.takeLoweredMs(11_500))
        assertEquals(500L, look.takeLoweredMs(12_000))
        assertEquals(0L, LookToTalk().takeLoweredMs(5000))
    }

    @Test
    fun onlyAFrontalFaceOfReasonableSizeIsLooking() {
        assertTrue(LookToTalk.isLooking(0.2f, 0f))
        assertTrue(LookToTalk.isLooking(0.2f, -25f))
        assertFalse(LookToTalk.isLooking(0.2f, 45f))
        assertFalse(LookToTalk.isLooking(0.03f, 0f))
    }

    @Test
    fun onlyAFaceWithinAboutAMetreIsLooking() {
        assertTrue(LookToTalk.isLooking(0.19f, 0f))
        // About 1.8 m away, like someone across the living room: not close enough.
        assertFalse(LookToTalk.isLooking(0.105f, 0f))
    }
}
