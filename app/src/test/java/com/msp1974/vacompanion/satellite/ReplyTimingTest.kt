package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ReplyTimingTest {

    private var now = 1_000L
    private val timing = ReplyTiming { now }

    // 22050 Hz, 16-bit mono: 44100 bytes a second.
    private fun start() = timing.onAudioStart(22050, 2, 1)

    @Test
    fun firstAudioIsTimedFromAudioStartAndOnlyOnce() {
        timing.onSpeechEnded()
        now += 1200
        start()
        now += 35
        assertEquals(
            "Reply: first audio after 35 ms (Home Assistant took 1200 ms from the end of speech to the reply)",
            timing.onAudioWritten(),
        )
        now += 50
        assertNull(timing.onAudioWritten())
    }

    @Test
    fun withoutSpeechOnlyTheDeviceSideIsTimed() {
        start()
        now += 12
        assertEquals("Reply: first audio after 12 ms", timing.onAudioWritten())
    }

    @Test
    fun nothingIsLoggedBeforeAudioStart() {
        assertNull(timing.onAudioWritten())
        assertNull(timing.onAudioStop())
    }

    @Test
    fun aReplySentInOneGoIsCalledThat() {
        start()
        now += 5
        repeat(43) { timing.onChunkReceived(2048); now += 1 } // ~2 s of audio in ~43 ms
        assertEquals(
            "Reply: received 1996 ms of audio in 43 chunks over 42 ms (all at once), first chunk 5 ms after audio-start",
            timing.onAudioStop(),
        )
    }

    @Test
    fun aStreamedReplyIsCalledThat() {
        start()
        repeat(10) { timing.onChunkReceived(4410); now += 100 } // 1 s of audio over 0.9 s
        assertEquals(
            "Reply: received 1000 ms of audio in 10 chunks over 900 ms (as it was spoken), first chunk 0 ms after audio-start",
            timing.onAudioStop(),
        )
    }

    @Test
    fun eachReplyStartsAfresh() {
        start()
        timing.onChunkReceived(44100)
        now += 10
        timing.onAudioWritten()
        start()
        now += 7
        assertEquals("Reply: first audio after 7 ms", timing.onAudioWritten())
    }
}
