package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import com.msp1974.vacompanion.wakeword.livekit.JarvisAgreement
import org.junit.Assert.*
import org.junit.Test

class MusicWakeTest {
    private val event = WakeWordDetection("hey_jarvis", "Hey Jarvis", false, 0.12f, musicScore = 0.51f)
    private val raw = WakeLevels(-25f, -28f)
    private val clean = WakeLevels(-24f, -36f)
    private fun recover(
        e: WakeWordDetection = event, t: Float = 0.90f, r: WakeLevels = raw, c: WakeLevels = clean,
        playing: Boolean = true, independent: Boolean = true, clipped: Float? = 0f,
    ) = PlaybackWake.recoverMusic(e, t, r, c, playing, independent, clipped)

    @Test fun maskedPhraseNeedsRoomVoteAndVerification() {
        assertNull(PlaybackWake.recoverPair(event.copy(companionScore = .51f), raw, clean, true))
        val candidate = recover()!!
        assertTrue(candidate.verifyPair && candidate.verifyOverlap && !candidate.detected)
        assertEquals(.51f, candidate.score, .00001f)
        assertTrue(WakeCheckPolicy.needsCheck(true, candidate.score, .90f, true, candidate.verifyPair))
        assertFalse(PlaybackWake.earlyDuck(candidate, raw, clean))
    }

    @Test fun evidenceMustScaleWithVoiceLift() {
        assertNull(recover(event.copy(musicScore = .34f)))
        assertNotNull(recover(event.copy(musicScore = .34f), r = WakeLevels(-24f, -28f), c = WakeLevels(-24f, -38f)))
        assertNull(recover(event.copy(musicScore = .49f), r = WakeLevels(-26f, -28f)))
        assertNotNull(recover(r = WakeLevels(-26f, -28f)))
        assertNull(recover(r = WakeLevels(-27f, -28f)))
    }

    @Test fun protectedSettingsAndMissingEvidence() {
        for (t in listOf(.65f, .95f, 1f, Float.NaN)) assertNull(recover(t = t))
        for (p in listOf(null, .29f, .90f, 1f, Float.NaN)) assertNull(recover(event.copy(musicScore = p)))
        for (v in listOf(null, Float.NaN, .006f)) assertNull(recover(clipped = v))
        assertNull(recover(event.copy(detected = true)))
        assertNull(recover(event.copy(wakeWordId = "other")))
        assertNull(recover(playing = false))
        assertNull(recover(independent = false))
        for (level in listOf(WakeLevels(null, -37f), WakeLevels(-60f, -80f), WakeLevels(-21f, -22f),
            WakeLevels(-21f, Float.NaN), WakeLevels(-21f, -100f))) {
            assertNull(recover(r = level))
            assertNull(recover(c = level))
        }
    }

    @Test fun adjacentPrimaryAndSustainedSecondaryAreBothRequired() {
        val gate = JarvisAgreement()
        repeat(25) { gate.observe(0f, 0f, false) }
        for (p in listOf(.6f, 0f, 0f, 0f, .44f)) gate.observe(p, 1f, false)
        assertNull(gate.musicScore)
        gate.observe(.29f, .97f, false)
        assertNull(gate.musicScore)
        gate.observe(.31f, 1f, false)
        assertEquals(.44f, gate.musicScore!!, .0001f)
        gate.observe(.94f, 1f, true)
        assertNull(gate.musicScore)
        repeat(24) { gate.observe(.5f, 1f, false) }
        assertNull(gate.musicScore)
        gate.reset()
        repeat(24) { gate.observe(.5f, 1f, false) }
        assertNull(gate.musicScore)
        gate.observe(.5f, 1f, false)
        assertNotNull(gate.musicScore)
        gate.observe(Float.NaN, 1f, false)
        assertNull(gate.musicScore)
    }
}
