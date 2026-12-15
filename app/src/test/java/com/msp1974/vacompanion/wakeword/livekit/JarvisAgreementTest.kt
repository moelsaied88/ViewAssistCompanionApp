package com.msp1974.vacompanion.wakeword.livekit

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.satellite.PlaybackWake
import org.junit.Assert.*
import org.junit.Test

class JarvisAgreementTest {
    private val gate = JarvisAgreement()
    private fun prime() { repeat(25) { gate.observe(0f, 0f, false) } }
    private fun support(): Float? {
        repeat(2) { gate.observe(0f, 1f, false) }
        return gate.observe(0f, 1f, false)
    }

    @Test fun repliesRequireStrongerSustainedSupportThanOrdinaryPairedWakes() {
        prime()
        repeat(3) { gate.observe(.65f, .994f, false) }
        assertFalse(gate.replyConfirmed)
        assertNotNull(gate.observe(.65f, .994f, false))
        repeat(3) { gate.observe(.65f, .999f, false) }
        assertTrue(gate.replyConfirmed)
        gate.observe(.7f, .98f, false)
        assertFalse(gate.replyConfirmed)
        repeat(3) { gate.observe(.65f, .999f, false) }
        assertTrue(gate.replyConfirmed)
        gate.reset()
        assertFalse(gate.replyConfirmed)
    }

    @Test fun oneDetectorAloneCannotRecover() {
        prime()
        repeat(30) { assertNull(gate.observe(0.2f, 1f, false)) }
        gate.reset()
        prime()
        repeat(30) { assertNull(gate.observe(0.8f, 0.98f, false)) }
    }

    @Test fun timelyAgreementUsesPrimaryScoreForVoting() {
        prime()
        gate.observe(0.44f, 0f, false)
        gate.observe(0f, 0f, false)
        assertEquals(0.44f, support()!!, 0.0001f)
    }

    @Test fun staleScoresAndSubscriptionChangesCannotPair() {
        prime()
        gate.observe(0.6f, 0f, false)
        repeat(2) { gate.observe(0f, 0f, false) }
        assertNull(support())
        gate.observe(0.65f, 0f, false)
        gate.reset()
        assertNull(support())
        repeat(20) { assertNull(gate.observe(.7f, 1f, false)) }
    }

    @Test fun normalWakeAndBadScoresNeverProduceASecondWake() {
        prime()
        gate.observe(0.99f, 1f, true)
        repeat(24) { assertNull(gate.observe(.5f, 1f, false)) }
        assertNull(gate.observe(Float.NaN, 1f, false))
        assertNull(support())
    }

    @Test fun foregroundMustSurviveEchoProcessing() {
        val speech = WakeLevels(-26f, -45f)
        val speaker = WakeLevels(-26f, -27f)
        assertTrue(PlaybackWake.paired(speech, speech, true))
        assertFalse(PlaybackWake.paired(speaker, speech, false))
        assertFalse(PlaybackWake.paired(speech, speaker, true))
        assertFalse(PlaybackWake.paired(speech, WakeLevels(null, null), false))
        assertFalse(PlaybackWake.paired(WakeLevels(-54f, -74f), speech, false))
        assertFalse(PlaybackWake.paired(speech, WakeLevels(-29f, -36f), true))
        assertTrue(PlaybackWake.paired(speech, WakeLevels(-29f, -36f), false))
    }
}
