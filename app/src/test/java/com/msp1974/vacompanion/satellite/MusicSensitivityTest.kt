package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import com.msp1974.vacompanion.wakeword.livekit.JarvisAgreement
import org.junit.Assert.*
import org.junit.Test

class MusicSensitivityTest {
    private val event = WakeWordDetection("hey_jarvis", "Hey Jarvis", false, 0.42f, adaptiveScore = .63f)
    private val music = WakeLevels(-24f, -31f)
    private val close = WakeLevels(-21f, -36f)
    private val steady = WakeLevels(-22f, -23f)
    private val masked = WakeLevels(-23f, -26f)
    private fun recover(
        e: WakeWordDetection = event, t: Float = .90f,
        raw: WakeLevels = music, clean: WakeLevels = music, playing: Boolean = true,
    ) = PlaybackWake.recoverAdaptive(e, t, raw, clean, playing)

    @Test fun closeVoiceOverMusicMustWinAndBeVerified() {
        val candidate = recover(raw = masked, clean = close)!!
        assertEquals(.63f, candidate.score, .0001f)
        assertFalse(candidate.detected)
        assertTrue(candidate.verifyPair && candidate.verifyOverlap)
        assertTrue(WakeCheckPolicy.needsCheck(true, candidate.score, .9f, true, candidate.verifyPair))
        assertNull(recover(raw = masked, clean = music))
    }

    @Test fun raisingBackgroundRequiresMoreEvidence() {
        val mid = WakeLevels(-24f, -29f)
        val high = WakeLevels(-24f, -28f)
        assertNotNull(recover())
        assertNull(recover(raw = mid, clean = mid))
        assertNotNull(recover(event.copy(adaptiveScore = .68f), raw = mid, clean = mid))
        assertNull(recover(event.copy(adaptiveScore = .74f), raw = high, clean = high))
        assertNotNull(recover(event.copy(adaptiveScore = .74f, strongOverlap = true), raw = high, clean = high))
    }

    @Test fun stationaryAudioAndDigitalSilenceStayOut() {
        for (x in listOf(steady, WakeLevels(null, null), WakeLevels(-100f, -100f),
            WakeLevels(-20f, -100f), WakeLevels(Float.NaN, -24f), WakeLevels(-20f, Float.NaN))) {
            assertNull(recover(raw = x, clean = close))
            assertNull(recover(raw = close, clean = x))
        }
    }

    @Test fun quietMusicCandidateStillRequiresVerification() {
        val raw = WakeLevels(-34f, -74f)
        val clean = WakeLevels(-21f, -77f)
        val match = event.copy(adaptiveScore = .70f, strongOverlap = true)
        val candidate = recover(match, raw = raw, clean = clean)!!
        assertEquals(.70f, candidate.score, .0001f)
        assertFalse(candidate.detected)
        assertTrue(candidate.verifyPair && candidate.verifyOverlap)
        assertTrue(WakeCheckPolicy.needsCheck(true, candidate.score, .9f, true, candidate.verifyPair))
        assertFalse(PlaybackWake.earlyDuck(candidate, raw, clean))
        assertNull(recover(match, .95f, raw, clean))
        assertNull(recover(match, .65f, raw, clean))
        assertNull(recover(match, .90f, raw, clean, playing = false))
    }

    @Test fun lowFloorCannotRescueWeakOrOneSidedEvidence() {
        val raw = WakeLevels(-34f, -74f)
        val clean = WakeLevels(-21f, -77f)
        val match = event.copy(adaptiveScore = .73f, strongOverlap = true)
        assertNull(recover(match.copy(strongOverlap = false), raw = raw, clean = clean))
        assertNull(recover(match.copy(adaptiveScore = .69f), raw = raw, clean = clean))
        assertNull(recover(match, raw = raw, clean = WakeLevels(-29f, -77f)))
        assertNull(recover(match, raw = WakeLevels(-34f, -86f), clean = clean))
        assertNull(recover(match, raw = raw, clean = WakeLevels(-21f, -100f)))
        assertNull(recover(match, raw = music, clean = clean))
        assertNull(recover(match, raw = raw, clean = music))
        assertNotNull(recover(match, raw = WakeLevels(-36f, -85f), clean = WakeLevels(-28f, -85f)))
    }

    @Test fun preserveDirectLookVacancyAndManualLimits() {
        for (t in listOf(.65f, .95f, 1f, Float.NaN)) assertNull(recover(t = t))
        assertNull(recover(event.copy(detected = true)))
        assertNull(recover(event.copy(score = .9f)))
        assertNull(recover(event.copy(wakeWordId = "other")))
        for (p in listOf(null, .54f, .90f, Float.NaN)) assertNull(recover(event.copy(adaptiveScore = p)))
    }

    @Test fun externalNoiseNeedsTheStrongerCompanionAndMeasuredNoise() {
        assertNull(recover(playing = false))
        val paired = event.copy(companionScore = .63f)
        assertNotNull(recover(paired, playing = false))
        assertNull(recover(paired, raw = WakeLevels(-25f, -52f), playing = false))
        assertNull(recover(paired, raw = masked, clean = close, playing = false))
    }

    private fun primed() = JarvisAgreement().apply { repeat(25) { observe(0f, 0f, false) } }

    @Test fun adjacentFramesRequiredEvenAtCircularBoundary() {
        val a = primed()
        for (v in listOf(.68f, 0f, 0f, 0f, .65f)) a.observe(v, 1f, false)
        assertNull(a.adaptiveScore)
        a.observe(.51f, 1f, false)
        assertEquals(.65f, a.adaptiveScore!!, .0001f)
        repeat(4) { a.observe(0f, 1f, false) }
        assertNull(a.adaptiveScore)
    }

    @Test fun matchNeedsCurrentAndSustainedConfidence() {
        val a = primed()
        repeat(4) { a.observe(.65f, .95f, false) }
        assertNull(a.adaptiveScore)
        repeat(3) { a.observe(.65f, .98f, false) }
        assertNotNull(a.adaptiveScore)
        a.observe(.65f, .94f, false)
        assertNull(a.adaptiveScore)
    }

    @Test fun directAndDiscontinuousAudioClearAdaptiveEvidence() {
        val a = primed()
        repeat(3) { a.observe(.65f, 1f, false) }
        assertNotNull(a.adaptiveScore)
        a.observe(.96f, 1f, true)
        assertNull(a.adaptiveScore)
        repeat(24) { a.observe(.65f, 1f, false) }
        assertNull(a.adaptiveScore)
        a.reset()
        repeat(24) { a.observe(.65f, 1f, false) }
        assertNull(a.adaptiveScore)
        a.observe(.65f, 1f, false)
        assertNotNull(a.adaptiveScore)
        a.observe(Float.NaN, 1f, false)
        assertNull(a.adaptiveScore)
    }
}
