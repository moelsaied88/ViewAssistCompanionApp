package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.EchoReference
import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.audio.ReplyEvidence
import com.msp1974.vacompanion.audio.ReplyEvidence.Kind
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class ReplyInterruptionTest {
    private val rng = Random(7)
    private fun noise(n: Int) = ShortArray(n) { rng.nextInt(-8000, 8000).toShort() }
    private val voice = noise(4480)
    private val mic = noise(1280)
    private val probe = ReplyEvidence()
    private val hit = WakeWordDetection("hey_jarvis", "Hey Jarvis", false, .21f, companionScore = .51f, replyConfirmed = true)
    private val near = WakeLevels(-24f, -42f)

    @Test fun voiceReferenceExcludesMusicAndClearsMissingSlots() {
        val ref = EchoReference { 1_000_000_000L }
        fun pcm(v: Short) = ByteBuffer.allocate(320).order(ByteOrder.LITTLE_ENDIAN).apply {
            repeat(160) { putShort(v) }
            rewind()
        }
        val src = ref.source("voice")
        src.push(pcm(6000), 16000, 1, EchoReference.Encoding.PCM_16, gain = .5f)
        ref.source("sendspin").push(pcm(8000), 16000, 1, EchoReference.Encoding.PCM_16)
        val out = ShortArray(320) { -3 }
        src.copyWindow(out, 1_010_000_000L, 0)
        assertTrue(out.take(160).all { it.toInt() == 0 })
        assertTrue(out.drop(160).all { it.toInt() == 3000 })
        src.copyWindow(out, 2_010_000_000L, 0)
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test fun delayedAndInvertedSpeakerCopiesAreRejected() {
        for (offset in listOf(0, 99, 807, 1912, 3200)) {
            probe.reset()
            val copy = ShortArray(1280) { (-voice[it + offset] / 3).toShort() }
            probe.observe(4, 1, 100, copy, voice)
            assertEquals(Kind.SELF, probe.state(4, 100))
            assertTrue(ReplyWake.rejectEcho(probe.state(4, 100), hit.copy(detected = true)))
            assertFalse(ReplyWake.rejectEcho(Kind.SELF, hit.copy(wakeWordId = "other")))
            assertFalse(ReplyWake.rejectEcho(Kind.UNKNOWN, hit))
        }
    }

    @Test fun turnRouteMuteAndDiscontinuityInvalidateEvidence() {
        repeat(3) { probe.observe(1, 12, it * 80L, mic, voice) }
        assertEquals(Kind.INDEPENDENT, probe.state(1, 160))
        assertEquals(Kind.UNKNOWN, probe.state(2, 160))
        assertEquals(Kind.UNKNOWN, probe.state(1, 361))
        probe.observe(1, 13, 240, mic, voice)
        assertEquals(Kind.UNKNOWN, probe.state(1, 240))
        repeat(4) { probe.observe(1, 13, 320 + it * 80L, mic, voice) }
        probe.reset()
        assertEquals(Kind.UNKNOWN, probe.state(1, 560))
        repeat(5) { probe.observe(1, 13, it * 80L, mic, ShortArray(4480)) }
        assertEquals(Kind.UNKNOWN, probe.state(1, 320))
    }

    @Test fun speakerReturningAfterMixedSpeechCannotVetoADelayedWake() {
        val echo = voice.copyOfRange(99, 1379)
        repeat(4) { probe.observe(4, 1, it * 80L, mic, voice) }
        repeat(10) { probe.observe(4, 1, 320 + it * 80L, echo, voice) }
        val delayed = probe.state(4, 1040)
        assertEquals(Kind.UNKNOWN, delayed)
        assertFalse(ReplyWake.rejectEcho(delayed, hit.copy(detected = true)))
        assertNull(recover(k = delayed))
        probe.observe(4, 1, 1120, echo, voice)
        assertEquals(Kind.SELF, probe.state(4, 1120))
    }

    @Test fun alternatingSpeechProtectsDirectWakesButNotWeakCandidates() {
        val echo = voice.copyOfRange(700, 1980)
        probe.observe(1, 12, 0, echo, voice)
        probe.observe(1, 12, 80, mic, voice)
        probe.observe(1, 12, 160, echo, voice)
        assertEquals(Kind.SELF, probe.state(1, 160))
        probe.observe(1, 12, 240, mic, voice)
        assertEquals(Kind.UNKNOWN, probe.state(1, 240))
        assertNull(recover(k = probe.state(1, 240)))
        probe.observe(2, 12, 320, mic, voice)
        probe.observe(2, 12, 400, ShortArray(1280), voice)
        probe.observe(2, 12, 480, mic, voice)
        probe.observe(2, 12, 560, echo, voice)
        assertEquals(Kind.SELF, probe.state(2, 560))
    }

    @Test fun singleSpikeCannotClaimAnIndependentSpeaker() {
        repeat(5) { probe.observe(2, 1, it * 80L, ShortArray(1280), voice) }
        probe.observe(2, 1, 400, mic, voice)
        assertEquals(Kind.UNKNOWN, probe.state(2, 400))
        probe.observe(2, 1, 480, mic, voice)
        assertEquals(Kind.INDEPENDENT, probe.state(2, 480))
        probe.observe(2, 1, 560, ShortArray(1280) { Short.MAX_VALUE }, voice)
        assertEquals(Kind.UNKNOWN, probe.state(2, 560))
    }

    private fun recover(e: WakeWordDetection = hit, k: Kind = Kind.INDEPENDENT, t: Float = .8f,
        margin: Float? = 0f, raw: WakeLevels = near, clean: WakeLevels = near,
        clip: Float? = 0f, age: Long = 80) =
        ReplyWake.recover(e, k, t, margin, raw, clean, clip, age, 123L)

    @Test fun pairedInterruptionRetainsPrimaryScoreAndNeedsVerification() {
        val ok = recover()!!
        assertTrue(ok.verifyPair && ok.verifyOverlap && !ok.detected)
        assertEquals(.51f, ok.score, .0001f)
        assertEquals(123L, ok.replyTurn!!)
        assertTrue(WakeCheckPolicy.needsCheck(true, ok.score, .80f, true, ok.verifyPair))
        assertNull(recover(hit.copy(companionScore = null, adaptiveScore = .57f)))
        assertNull(recover(hit.copy(replyConfirmed = false)))
    }

    @Test fun weakStaleSingleModelAndProtectedSettingsStayOut() {
        for (v in listOf(Kind.UNKNOWN, Kind.SELF)) assertNull(recover(k = v))
        for (v in listOf(.65f, .95f, Float.NaN)) assertNull(recover(t = v))
        for (v in listOf(null, .01f, Float.NaN)) assertNull(recover(margin = v))
        for (v in listOf(null, .01f, Float.NaN)) assertNull(recover(clip = v))
        for (v in listOf(null, .41f, .91f, Float.NaN)) assertNull(recover(hit.copy(companionScore = v)))
        assertNull(recover(hit.copy(detected = true)))
        assertNull(recover(hit.copy(wakeWordId = "other")))
        assertNull(recover(raw = WakeLevels(-24f, -26f)))
        assertNull(recover(clean = WakeLevels(-24f, -32f)))
        assertNull(recover(clean = WakeLevels(null, -32f)))
        assertNull(recover(age = 241L))
        assertNull(recover(age = -1L))
    }

    @Test fun earlyDipRequiresBothChecksAndNeverInterruptsByItself() {
        val dip = ReplyOverlap(16000, 2, 1)
        val block = ByteArray(1280) { 42 }
        assertSame(block, dip.mix(block, 0L, true, true) { true })
        assertSame(block, dip.mix(block, 319L, true, true) { true })
        assertSame(block, dip.mix(block, 320L, true, false) { true })
        assertSame(block, dip.mix(block, 320L, true, true) { false })
        assertNotSame(block, dip.mix(block, 400L, true, true) { true })
        assertSame(block, dip.mix(block, 410L, false, true) { true })
    }

    @Test fun longPacketsAllowTimelyChecksWithoutChangingSamples() {
        val reply = ReplyOverlap(24000, 2, 2)
        val block = rng.nextBytes(96000)
        val out = java.io.ByteArrayOutputStream()
        reply.slices(block) {
            assertTrue(it.size <= 3840 && it.size % 4 == 0)
            out.write(it)
            true
        }
        assertArrayEquals(block, out.toByteArray())
        var writes = 0
        reply.slices(block) { ++writes < 2 }
        assertEquals(2, writes)
    }
}
