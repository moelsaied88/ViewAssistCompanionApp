package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class FollowUpWindowTest {

    // 80 ms frames whose first sample says which frame it is; loud ones count as speech.
    private fun quiet(n: Int) = ShortArray(1280).also { it[0] = n.toShort() }
    private fun loud(n: Int) = ShortArray(1280) { if (it % 2 == 0) 8000 else -8000 }.also { it[0] = n.toShort() }
    private fun List<ShortArray>.ids() = map { it[0].toInt() }

    private fun newMic() = MutableSharedFlow<ShortArray>(extraBufferCapacity = 256)

    @Test
    fun withNoSpeechNothingIsPassedOn() = runBlocking {
        val mic = newMic()
        val window = FollowUpWindow(mic, this, SpeechOnsetDetector(settleMs = 0))
        repeat(20) { mic.emit(quiet(it)); yield() }
        assertFalse(window.awaitSpeech(50))
        window.cancel()
        assertTrue(window.frames.toList().isEmpty())
    }

    @Test
    fun speechPassesOnTheAudioFromJustBeforeItThenLiveAudio() = runBlocking {
        val mic = newMic()
        // 160 ms of pre-roll: two frames.
        val window = FollowUpWindow(mic, this, SpeechOnsetDetector(settleMs = 0), preRollMs = 160)
        val heard = async { window.awaitSpeech(5000) }
        yield()
        for (i in 1..5) { mic.emit(quiet(i)); yield() }
        // Three loud frames: 240 ms, heard on the third.
        for (i in 6..8) { mic.emit(loud(i)); yield() }
        assertTrue(heard.await())
        for (i in 9..10) { mic.emit(quiet(i)); yield() }
        val frames = window.frames.take(4).toList()
        // Only the last 160 ms before (and including) the frame that decided it, then live.
        assertEquals(listOf(7, 8, 9, 10), frames.ids())
        window.cancel()
    }

    @Test
    fun cancellingStopsListeningToTheMicrophone() = runBlocking {
        val mic = newMic()
        val window = FollowUpWindow(mic, this)
        assertEquals(1, mic.subscriptionCount.value)
        window.cancel()
        yield()
        assertEquals(0, mic.subscriptionCount.value)
        assertFalse(window.awaitSpeech(10))
    }
}
