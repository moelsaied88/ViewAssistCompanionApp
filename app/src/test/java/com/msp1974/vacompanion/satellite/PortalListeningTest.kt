package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender
import org.junit.Assert.*
import org.junit.Test

class PortalListeningTest {
    private fun frame(level: Int) = ShortArray(1280) { (if (it % 2 == 0) level else -level).toShort() }

    private fun audio(background: Int, phrase: Int, count: Int = 4): MicLevelMonitor.WakeLevels {
        val mic = MicLevelMonitor()
        repeat(54) { mic.update(frame(background)) }
        repeat(count) { mic.update(frame(phrase)) }
        return mic.wakeLevels()
    }

    @Test fun strongWakeAtStrictThresholdHasAFastPath() {
        assertFalse(WakeCheckPolicy.needsCheck(true, 0.98f, 0.95f, false, riseDb = 11f))
        assertTrue(WakeCheckPolicy.needsCheck(true, 0.96f, 0.95f, false))
        assertTrue(WakeCheckPolicy.needsCheck(true, 0.99f, 0.95f, false, riseDb = 1f))
        assertTrue(WakeCheckPolicy.needsCheck(true, Float.NaN, 0.95f, true))
        assertTrue(WakeCheckPolicy.needsCheck(true, 0.90f, 0.95f, true, nearMiss = true))
    }

    @Test fun loudPlaybackOrOneKnockCannotQualifyAsSpeech() {
        val music = audio(2000, 2000)
        val knock = audio(200, 24000, 1)
        val speech = audio(200, 1700)
        assertTrue(speech.voteDbfs(false)!! > music.voteDbfs(true)!! + 3f)
        assertTrue(speech.voteDbfs(false)!! > knock.voteDbfs(false)!! + 3f)
        assertFalse(PlaybackWake.foreground(music, speech))
        assertFalse(PlaybackWake.foreground(speech, music))
        assertFalse(PlaybackWake.foreground(knock, speech))
        assertFalse(PlaybackWake.foreground(speech, MicLevelMonitor().wakeLevels()))
        assertTrue(PlaybackWake.foreground(speech, speech))
    }

    @Test fun narrowRecoveryBandLeavesNormalWakesAlone() {
        assertTrue(PlaybackWake.eligible(0.90f, 0.95f))
        assertFalse(PlaybackWake.eligible(0.86f, 0.95f))
        assertFalse(PlaybackWake.eligible(0.79f, 0.81f))
        assertFalse(PlaybackWake.eligible(0.95f, 0.95f))
        assertFalse(PlaybackWake.eligible(0.66f, 0.70f))
    }

    @Test fun steadyBackgroundDoesNotStartAnAutomaticFollowUp() {
        val minimum = audio(660, 2500).followUpMinimum()
        val detector = SpeechOnsetDetector(minLevelDbfs = minimum)
        repeat(24) { assertFalse(detector.onFrame(frame(660))) }
        repeat(4) { detector.onFrame(frame(2700)) }
        assertTrue(detector.onFrame(frame(2700)))
        assertEquals(-42f, audio(5, 800).followUpMinimum(), 0.01f)
    }

    @Test fun foregroundBreaksCloseTiesOnly() {
        val intended = Contender("a", "a", 0.86f, -31f, foreground = true)
        fun winner(db: Float, replying: Boolean = false, near: Boolean = false) =
            WakeWordArbiter.pickWithRule(listOf(intended, Contender("b", "b", 0.98f, db,
                responding = replying, near = near)), "b")!!.contender.sender
        assertEquals("a", winner(-29f))
        assertEquals("b", winner(-25f))
        assertEquals("b", winner(-32f, replying = true))
        assertEquals("b", winner(-24f, near = true))
        assertTrue(audio(300, 1000).foreground(true))
        assertFalse(audio(300, 1000).foreground(false))
        assertFalse(audio(300, 320).foreground(true))
    }
}
