package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearMissGateTest {

    @Test
    fun aScoreJustUnderTheThresholdIsANearMiss() {
        assertTrue(NearMissGate().onScore("hey_jarvis", 0.62f, 0.7f, 1000))
    }

    @Test
    fun aScoreAtTheThresholdIsADetectionNotANearMiss() {
        assertFalse(NearMissGate().onScore("hey_jarvis", 0.7f, 0.7f, 1000))
    }

    @Test
    fun aScoreFarUnderTheThresholdIsNothing() {
        assertFalse(NearMissGate().onScore("hey_jarvis", 0.45f, 0.8f, 1000))
    }

    @Test
    fun theFloorIsNeverUnderTheMinimum() {
        assertEquals(0.6f, NearMissGate.floor(0.8f), 0.001f)
        assertEquals(NearMissGate.MIN_SCORE, NearMissGate.floor(0.5f), 0.001f)
        assertFalse(NearMissGate().onScore("hey_jarvis", 0.4f, 0.5f, 1000))
    }

    @Test
    fun oneNearMissPerCooldown() {
        val gate = NearMissGate(cooldownMs = 2000)
        assertTrue(gate.onScore("hey_jarvis", 0.6f, 0.7f, 1000))
        assertFalse(gate.onScore("hey_jarvis", 0.65f, 0.7f, 1080))
        assertTrue(gate.onScore("hey_jarvis", 0.6f, 0.7f, 3000))
    }

    @Test
    fun noNearMissJustAfterADetection() {
        val gate = NearMissGate(cooldownMs = 2000)
        gate.onDetected("hey_jarvis", 1000)
        assertFalse(gate.onScore("hey_jarvis", 0.6f, 0.7f, 1500))
    }

    @Test
    fun eachWakeWordHasItsOwnCooldown() {
        val gate = NearMissGate(cooldownMs = 2000)
        assertTrue(gate.onScore("hey_jarvis", 0.6f, 0.7f, 1000))
        assertTrue(gate.onScore("ok_nabu", 0.6f, 0.7f, 1000))
    }
}
