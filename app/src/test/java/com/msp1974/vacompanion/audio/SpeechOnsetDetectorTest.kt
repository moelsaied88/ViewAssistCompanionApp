package com.msp1974.vacompanion.audio

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

class SpeechOnsetDetectorTest {

    /** An 80 ms frame (as the microphone gives) of a tone at [dbfs] RMS. */
    private fun frame(dbfs: Float, samples: Int = 1280): ShortArray {
        val amplitude = 32768.0 * 10.0.pow(dbfs / 20.0) * sqrt(2.0)
        return ShortArray(samples) { (amplitude * sin(2 * PI * 300 * it / 16000)).toInt().toShort() }
    }

    private fun silence(samples: Int = 1280) = ShortArray(samples)

    private fun SpeechOnsetDetector.feed(vararg frames: ShortArray): Boolean =
        frames.map { onFrame(it) }.last()

    @Test
    fun quietRoomIsNotSpeech() {
        val d = SpeechOnsetDetector()
        repeat(60) { assertFalse(d.onFrame(frame(-65f))) }
    }

    @Test
    fun gatedSilenceIsNotSpeech() {
        val d = SpeechOnsetDetector()
        repeat(60) { assertFalse(d.onFrame(silence())) }
    }

    @Test
    fun speechOverAQuietRoomIsHeard() {
        val d = SpeechOnsetDetector()
        repeat(5) { d.onFrame(frame(-65f)) }
        assertFalse(d.onFrame(frame(-25f)))
        assertFalse(d.onFrame(frame(-25f)))
        // 240 ms in all, over the 200 ms needed.
        assertTrue(d.onFrame(frame(-25f)))
        // And stays heard.
        assertTrue(d.onFrame(frame(-65f)))
    }

    @Test
    fun aShortClickIsNotSpeech() {
        val d = SpeechOnsetDetector()
        repeat(5) { d.onFrame(frame(-65f)) }
        assertFalse(d.feed(frame(-20f), frame(-65f), frame(-65f), frame(-65f), frame(-65f)))
        assertFalse(d.feed(frame(-20f), frame(-65f), frame(-65f), frame(-65f), frame(-65f)))
    }

    @Test
    fun shortDipsBetweenSyllablesStillCount() {
        val d = SpeechOnsetDetector()
        repeat(5) { d.onFrame(frame(-65f)) }
        assertFalse(d.feed(frame(-25f), frame(-65f), frame(-25f), frame(-65f)))
        assertTrue(d.onFrame(frame(-25f)))
    }

    @Test
    fun theStartOnlySetsTheBackground() {
        // Loud audio in the first 160 ms (the reply's echo dying away) can't count as speech.
        val d = SpeechOnsetDetector()
        assertFalse(d.feed(frame(-25f), frame(-25f)))
        assertFalse(d.onFrame(frame(-65f)))
    }

    @Test
    fun alreadySpeakingWhenItStartsIsStillHeard() {
        // The background is capped, so speech from the very start still stands out.
        val d = SpeechOnsetDetector()
        var heard = false
        repeat(8) { heard = d.onFrame(frame(-25f)) }
        assertTrue(heard)
    }

    @Test
    fun steadyNoiseRaisesTheBackgroundOnlyToItsCap() {
        val d = SpeechOnsetDetector()
        repeat(100) { assertFalse(d.onFrame(frame(-55f))) }
        assertTrue(d.backgroundDbfs!! <= SpeechOnsetDetector.MAX_FLOOR_DBFS)
    }

    @Test
    fun quietSoundUnderTheMinimumLevelIsNotSpeech() {
        // 25 dB over a very quiet room, but still under -42 dBFS.
        val d = SpeechOnsetDetector()
        repeat(5) { d.onFrame(frame(-75f)) }
        repeat(20) { assertFalse(d.onFrame(frame(-48f))) }
    }
}
