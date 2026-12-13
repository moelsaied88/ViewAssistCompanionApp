package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeCheckPolicyTest {

    @Test
    fun aBorderlineScoreIsChecked() {
        assertTrue(WakeCheckPolicy.needsCheck(true, 0.82f, 0.8f, closeFaceLooking = false))
    }

    @Test
    fun aClearScoreSkipsTheCheck() {
        assertFalse(WakeCheckPolicy.needsCheck(true, 0.88f, 0.8f, closeFaceLooking = false))
        assertFalse(WakeCheckPolicy.needsCheck(true, 0.77f, 0.7f, closeFaceLooking = false))
    }

    @Test
    fun aCloseFaceLookingSkipsTheCheck() {
        assertFalse(WakeCheckPolicy.needsCheck(true, 0.66f, 0.8f, closeFaceLooking = true))
    }

    @Test
    fun aNearMissIsAlwaysChecked() {
        assertTrue(WakeCheckPolicy.needsCheck(true, 0.95f, 0.8f, closeFaceLooking = true, nearMiss = true))
    }

    @Test
    fun withTheSettingOffEverythingIsChecked() {
        assertTrue(WakeCheckPolicy.needsCheck(false, 0.99f, 0.8f, closeFaceLooking = true))
    }
}
