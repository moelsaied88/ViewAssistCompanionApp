package com.msp1974.vacompanion.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeDuckPolicyTest {
    @Test
    fun aSpokenWakeWordAtTheUsualThresholdDucks() {
        assertTrue(WakeDuckPolicy.isConfirmedWake("hey_jarvis", 0.80f, 0.80f))
        assertTrue(WakeDuckPolicy.isConfirmedWake("hey_jarvis", 0.95f, 0.80f))
    }

    @Test
    fun oneThatOnlyPassedTheLookToTalkThresholdDoesNot() {
        // Detected at a threshold lowered because the camera saw a face, below the usual one.
        assertFalse(WakeDuckPolicy.isConfirmedWake("hey_jarvis", 0.62f, 0.80f))
    }

    @Test
    fun aManualWakeNeverDucks() {
        assertFalse(WakeDuckPolicy.isConfirmedWake(WakeDuckPolicy.MANUAL_WAKE_ID, 1.0f, 0.80f))
    }
}
