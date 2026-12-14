package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.audio.QuietLead
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Rule
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import org.junit.Assert.*
import org.junit.Test

class AdaptiveListeningTest {
    private fun samples(start: Int) = List(25) { index ->
        ShortArray(1280) { if (index >= start) 300 else 0 }
    }

    @Test fun trimOnlyBeforeSpeechAndLeavePadding() {
        assertEquals(10240, QuietLead.drop(samples(10), 32000))
        assertEquals(2560, QuietLead.drop(samples(4), 32000))
        assertEquals(0, QuietLead.drop(samples(0), 32000))
        assertEquals(0, QuietLead.drop(samples(25), 32000))
        assertEquals(0, QuietLead.drop(samples(10).take(17), 21760))
    }

    @Test fun transientOrQuietSpeechPreventsTrim() {
        val audio = samples(20)
        audio[0][1] = Short.MIN_VALUE
        assertEquals(0, QuietLead.drop(audio, 32000))
        audio[0].fill(31)
        assertEquals(0, QuietLead.drop(audio, 32000))
    }

    private fun pair(score: Float, raw: Float, clean: Float, playing: Boolean = true) =
        PlaybackWake.recoverPair(WakeWordDetection("hey_jarvis", "Hey Jarvis", false, 0.35f,
            companionScore = score), WakeLevels(-28f, raw), WakeLevels(-25f, clean), playing)

    @Test fun maskedVoiceStillNeedsVerificationAndTwoModels() {
        assertTrue(pair(0.70f, -32f, -42f)?.verifyPair == true)
        assertNull(pair(0.64f, -32f, -42f))
        assertNull(pair(0.70f, -32f, -42f, false))
        assertNull(pair(0.70f, -29f, -42f))
        assertNull(pair(0.70f, -32f, -36f))
    }

    @Test fun steadyLoudspeakerGetsNoBoost() {
        val raw = WakeLevels(-10f, -11f)
        val weak = WakeLevels(-33f, -34f)
        assertEquals(-18f, WakePreview.vote(raw, weak, true)!!, 0.001f)
        assertEquals(1, WakePreview.clarity(raw, weak))
        assertNull(WakePreview.clarity(raw, WakeLevels(null, null)))
    }

    private fun room(name: String, lift: Int?, db: Float = -26f, score: Float = 0.90f) =
        Contender(name, name, score, db, clarity = lift)

    @Test fun speechBreaksNearTieOnlyWithCompleteEvidence() {
        val a = room("a", 6, score = 0.92f)
        val b = room("b", 14)
        assertEquals(Rule.CLEAR_SPEECH, WakeWordArbiter.pickWithRule(listOf(a, b), "a")!!.rule)
        assertEquals("b", WakeWordArbiter.pick(listOf(b, a), "a")!!.sender)
        assertEquals("a", WakeWordArbiter.pick(listOf(a, room("b", null)), "a")!!.sender)
        assertEquals("a", WakeWordArbiter.pick(listOf(a, room("b", 16, -31f)), "a")!!.sender)
        assertEquals("a", WakeWordArbiter.pick(listOf(a, room("b", 16, score = 0.84f)), "a")!!.sender)
    }

    @Test fun continuationYieldsToMovementOrTimeout() {
        var now = 1000L
        val arbiter = WakeWordArbiter { now }
        val a = room("a", 12)
        val b = room("b", 11, score = 0.96f)
        arbiter.decide("wake", listOf(a))
        now += 12000
        assertEquals(Rule.CONTINUATION, arbiter.decide("wake", listOf(a,b))!!.rule)
        now += 16000
        assertEquals("b", arbiter.decide("wake", listOf(a,b))!!.winner.sender)
        assertEquals("a", arbiter.decide("wake", listOf(room("a", 12, -20f),b))!!.winner.sender)
    }

    @Test fun onlySustainedOnsetAtWindowEdgeGetsGrace() {
        val detector = SpeechOnsetDetector(minLevelDbfs = -30f, minSpeechMs = 280)
        val quiet = ShortArray(1280)
        val loud = ShortArray(1280) { 4000 }
        repeat(3) { assertFalse(detector.onFrame(quiet)) }
        assertFalse(detector.pendingSpeech)
        assertFalse(detector.onFrame(loud))
        assertFalse(detector.pendingSpeech)
        assertFalse(detector.onFrame(loud))
        assertTrue(detector.pendingSpeech)
        repeat(4) { assertFalse(detector.onFrame(quiet)) }
        assertFalse(detector.pendingSpeech)
        repeat(3) { assertFalse(detector.onFrame(loud)) }
        assertTrue(detector.onFrame(loud))
        assertFalse(detector.pendingSpeech)
    }
}
