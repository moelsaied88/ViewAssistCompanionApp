package com.msp1974.vacompanion.wakeword

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.satellite.PlaybackWake
import com.msp1974.vacompanion.satellite.WakeCheckPolicy
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.AudioResult.WakeDetected
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import com.msp1974.vacompanion.wakeword.livekit.JarvisAgreement
import org.junit.Assert.*
import org.junit.Test

class WakeHandoffTest {
    private val foreground = WakeLevels(-26f, -46f)
    private val source = WakeWordDetection("hey_jarvis", "Hey Jarvis", false,
        .014f, vadScore = .53f, timestamp = 123456L)

    @Test fun agreementSurvivesBridgeAndStillNeedsServerVerification() {
        val agreement = JarvisAgreement()
        repeat(25) { agreement.observe(0f, 0f, false) }
        agreement.observe(.52f, 1f, false)
        agreement.observe(.01f, 1f, false)
        val score = agreement.observe(.03f, 1f, false)
        val event = WakeDetected(source.copy(companionScore = score)).atWakeThreshold(.95f).detection
        assertFalse(event.detected)
        assertEquals(source.timestamp, event.timestamp)
        assertEquals(source.vadScore, event.vadScore, 0f)
        val recovered = requireNotNull(PlaybackWake.recoverPair(event, foreground, foreground, true))
        assertEquals(.52f, recovered.score, 0f)
        assertTrue(recovered.verifyPair)
        val gate = DetectionRearmGate(clock = { 100L })
        assertEquals(DetectionRearmGate.Outcome.FRESH,
            gate.onScore(event.wakeWordId, recovered.score, recovered.verifyPair, .95f))
        assertTrue(WakeCheckPolicy.needsCheck(true, recovered.score, .95f, true, recovered.verifyPair))
    }

    @Test fun normalWakeRemainsPrimaryAndKeepsItsTimestamp() {
        val event = WakeDetected(source.copy(score = .986f)).atWakeThreshold(.985f).detection
        assertTrue(event.detected)
        assertEquals(.98f, event.score, .0001f)
        assertEquals(source.timestamp, event.timestamp)
        assertNull(PlaybackWake.recoverPair(event, foreground, foreground, false))
        assertFalse(event.verifyPair)
    }

    @Test fun noAgreementNoPromotion() {
        for (score in listOf(null, .31f, Float.NaN, 1.1f)) {
            val item = WakeDetected(source.copy(companionScore = score)).atWakeThreshold(.70f)
            assertNull(PlaybackWake.recoverPair(item.detection, foreground, foreground, false))
        }
    }

    @Test fun ownMusicOrAnotherPhraseCannotSupplyTheEvidence() {
        val event = WakeDetected(source.copy(companionScore = .64f)).atWakeThreshold(.95f).detection
        assertNull(PlaybackWake.recoverPair(event, foreground, WakeLevels(-24f, -30f), true))
        assertNull(PlaybackWake.recoverPair(event.copy(wakeWordId = "other"), foreground, foreground, false))
        assertNull(PlaybackWake.recoverPair(event.copy(detected = true), foreground, foreground, false))
    }
}
