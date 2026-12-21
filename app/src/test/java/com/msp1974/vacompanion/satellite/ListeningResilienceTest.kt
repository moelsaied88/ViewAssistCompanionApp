package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.audio.RoomNoise
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import com.msp1974.vacompanion.wakeword.livekit.CompanionBudget
import com.msp1974.vacompanion.wakeword.livekit.CompanionBudget.Step
import org.junit.Assert.*
import org.junit.Test

class ListeningResilienceTest {
    private val raw = WakeLevels(-25f, -34f)
    private val clean = WakeLevels(-23f, -42f)
    private val steady = WakeLevels(-28f, -29f)

    private fun CompanionBudget.expectPause(at: Long, duration: Long) {
        assertTrue(accepts(at - 400))
        repeat(4) { assertEquals(Step.CONTINUE, observe(at - 320 + it * 80, 36)) }
        assertEquals(Step.COOL_DOWN, observe(at, 40))
        assertEquals(at + duration, resumeAt)
        assertFalse(accepts(resumeAt - 1))
        assertTrue(accepts(resumeAt))
    }

    @Test fun sustainedOverloadAlwaysGetsAnotherRetry() {
        val b = CompanionBudget()
        repeat(12) {
            b.expectPause(b.resumeAt + 400, 2_000)
            b.expectPause(b.resumeAt + 400, 8_000)
            val third = b.resumeAt + 400
            b.expectPause(third, 300_000)
            b.expectPause(b.resumeAt + 400, 1_499_600)
            assertEquals(third + 1_800_000, b.resumeAt)
        }
    }

    @Test fun individualPausesExpireAtTenMinutes() {
        for (age in listOf(599_999L, 600_000L)) {
            val b = CompanionBudget()
            b.expectPause(400, 2_000)
            b.expectPause(3_000, 8_000)
            b.expectPause(400 + age, if (age < 600_000) 300_000 else 8_000)
        }
    }

    @Test fun hourlyBurstsStayIsolatedDespiteASlowFrameEveryFiftySeconds() {
        val b = CompanionBudget()
        repeat(24) {
            val burst = it * 3_600_000L + 400
            b.expectPause(burst, 2_000)
            for (t in burst + 2_080..burst + 3_599_600 step 80L) {
                val elapsed = if ((t - burst) % 50_000 == 0L) 50L else 20L
                assertEquals(Step.CONTINUE, b.observe(t, elapsed))
            }
        }
    }

    @Test fun healthyResetKeepsThirtyMinuteLimitUntilExactExpiry() {
        for (offset in listOf(-1L, 0L)) {
            val b = CompanionBudget()
            b.expectPause(400, 2_000)
            b.expectPause(3_000, 8_000)
            b.expectPause(12_000, 300_000)
            repeat(750) { assertEquals(Step.CONTINUE, b.observe(312_080L + it * 80, 35)) }
            b.expectPause(373_000, 2_000)
            b.expectPause(1_800_000, 2_000)
            b.expectPause(1_803_000, 8_000)
            b.expectPause(1_812_000 + offset, if (offset < 0) 8_000 else 300_000)
        }
    }

    @Test fun healthyResetRequires750ConsecutiveFastFrames() {
        for (count in 749..751) {
            val b = CompanionBudget()
            b.expectPause(400, 2_000)
            repeat(count) { assertEquals(Step.CONTINUE, b.observe(2_480L + it * 80, 35)) }
            b.expectPause(63_000, if (count < 750) 8_000 else 2_000)
        }
    }

    @Test fun fastFrameRepaysOnlyOneSlowFrame() {
        val b = CompanionBudget()
        repeat(4) { assertEquals(Step.CONTINUE, b.observe(it * 80L, 36)) }
        assertEquals(Step.CONTINUE, b.observe(320, 35))
        assertEquals(Step.CONTINUE, b.observe(400, 36))
        assertEquals(Step.COOL_DOWN, b.observe(480, 36))
    }

    @Test fun isolatedSlowFramesDoNotTripBudget() {
        val b = CompanionBudget()
        repeat(120) { assertEquals(Step.CONTINUE, b.observe(it*80L, if (it%2==0) 51 else 35)) }
    }

    @Test fun ignoresPhraseAndResetsNoiseHistory() {
        val n = RoomNoise()
        repeat(32) { n.add(1e-5, 250f) }
        repeat(8) { n.add(0.1, 250f) }
        assertEquals(-50f, n.floor(-50f)!!, 0.01f)
        n.reset()
        assertNull(n.floor(null))
        assertEquals(-51f, n.floor(-51f)!!, 0.01f)
    }

    @Test fun fluctuatingNoiseIsBoundedAndQuietRoomsRecover() {
        val n = RoomNoise()
        repeat(120) { n.add(if (it%2==0) 0.0001 else 0.00001, 250f) }
        assertEquals(-46f, n.floor(-50f)!!, 0.01f)
        assertEquals(-60f, n.floor(-60f)!!, 0.01f)
        repeat(108) { n.add(1e-6, 250f) }
        assertEquals(-52f, n.floor(-52f)!!, 0.01f)
    }

    @Test fun oneKnockCannotTriggerReplyDip() {
        for (size in listOf(160, 1280)) {
            val m = MicLevelMonitor()
            val noise = ShortArray(size) { 200 }
            val speech = ShortArray(size) { 4000 }
            repeat(19200/size) { m.update(noise) }
            m.update(speech)
            assertFalse(ReplyOverlap.nearby(m.onsetLevels(), m.onsetLevels()))
            repeat(2560/size) { m.update(speech) }
            assertTrue(ReplyOverlap.nearby(m.onsetLevels(), m.onsetLevels()))
            m.reset()
            assertNull(m.onsetLevels().speech)
        }
    }

    @Test fun replyRequiresCleanEvidenceAndRecentSpeech() {
        assertTrue(ReplyOverlap.nearby(raw, clean))
        assertFalse(ReplyOverlap.nearby(steady, clean))
        assertFalse(ReplyOverlap.nearby(raw, steady))
        assertFalse(ReplyOverlap.nearby(WakeLevels(null, null), clean))
        assertFalse(ReplyOverlap.earlyRepeat(1099, raw, clean))
        assertTrue(ReplyOverlap.earlyRepeat(1100, raw, clean))
        assertFalse(ReplyOverlap.earlyRepeat(1500, raw, steady))
        assertFalse(ReplyOverlap.earlyRepeat(2000, raw, clean))
    }

    @Test fun pcmRestoresAndDoesNotRetriggerOnSustainedSound() {
        val dip = ReplyOverlap(16000, 2, 2)
        val buf = ByteArray(16000) { if (it%4 == 1) 64 else if (it%4 == 3) -64 else 0 }
        fun sample(b: ByteArray, n: Int) = (b[n].toInt() and 255) or (b[n+1].toInt() shl 8)
        assertSame(buf, dip.mix(buf, 0, true) { true })
        assertSame(buf, dip.mix(buf, 1099, true) { true })
        val low = dip.mix(buf, 1100, true) { true }
        assertEquals(16384, sample(buf, 8000))
        assertEquals(7537, sample(low, 8000))
        assertEquals(-7537, sample(low, 8002))
        assertEquals(16384, sample(dip.mix(buf, 1620, true) { true }, 12000))
        assertSame(buf, dip.mix(buf, 3000, true) { true })
        assertSame(buf, dip.mix(buf, 3200, true) { false })
        assertNotSame(buf, dip.mix(buf, 3400, true) { true })
        assertSame(buf, dip.mix(buf, 3420, false) { true })
    }

    @Test fun invalidOrUnsupportedAudioNeverChanges() {
        val buf=ByteArray(21)
        assertSame(buf, ReplyOverlap(16000, 2, 1).mix(buf, 0, true) { error("invalid") })
        assertSame(buf, ReplyOverlap(16000, 1, 1).mix(buf, 0, true) { error("unsupported") })
    }

    @Test fun noisyCandidatesStillRequireVerification() {
        assertTrue(WakePreview.backgroundRisk(steady, clean))
        assertTrue(WakePreview.backgroundRisk(raw, steady))
        assertFalse(WakePreview.backgroundRisk(raw, clean))
        assertFalse(WakePreview.backgroundRisk(WakeLevels(-55f,-59f), WakeLevels(-52f,-57f)))
    }

    @Test fun onlyStrongLocalPlaybackEvidenceGetsEarlyMusicDuck() {
        val event = WakeWordDetection("hey_jarvis", "Hey Jarvis", false, 0.85f, verifyPlayback=true)
        assertTrue(PlaybackWake.earlyDuck(event, raw, clean))
        assertFalse(PlaybackWake.earlyDuck(event, raw, steady))
        assertFalse(PlaybackWake.earlyDuck(event.copy(verifyPlayback=false), raw, clean))
        assertFalse(PlaybackWake.earlyDuck(event.copy(score=0.55f), raw, clean))
        assertFalse(PlaybackWake.earlyDuck(event.copy(wakeWordId="manual_wake"), raw, clean))
    }
}
