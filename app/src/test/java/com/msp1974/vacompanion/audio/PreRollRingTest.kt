package com.msp1974.vacompanion.audio

import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PreRollRingTest {
    @Test
    fun quietPrefixTrimCountsSamplesAndKeepsEveryWordThroughLiveHandoff() = runBlocking {
        val mic = newMic()
        val ring = PreRollRing(mic, this)
        ring.start()
        settle()
        repeat(25) { mic.emit(frame(if (it < 10) 0 else 1000 + it, 1280)) }
        settle()
        val buffer = DetectionBuffer(ring, trimQuiet = true)
        try {
            assertEquals(1360, buffer.preRollMs)
            mic.emit(frame(2345, 1280))
            val got = kotlinx.coroutines.withTimeout(1500L) { buffer.frames.take(18).toList() }
            assertEquals(listOf(0, 0) + (1010..1024).toList() + 2345, got.values())
        } finally {
            buffer.cancel()
            ring.stop()
        }
    }


    private fun frame(n: Int, size: Int = 1) = ShortArray(size) { n.toShort() }

    private fun List<ShortArray>.values() = map { it[0].toInt() }

    private fun newMic() = MutableSharedFlow<ShortArray>(extraBufferCapacity = 256)

    private suspend fun settle() = repeat(5) { yield() }

    @Test
    fun handsOverWhatWasKeptThenLiveAudioWithNothingMissedOrRepeated() = runBlocking {
        val mic = newMic()
        val ring = PreRollRing(mic, this)
        ring.start()
        settle()
        (1..3).forEach { mic.emit(frame(it)) }
        settle()

        val buffer = DetectionBuffer(ring)
        val read = async { buffer.frames.take(6).toList() }
        settle()
        (4..6).forEach { mic.emit(frame(it)) }

        assertEquals(listOf(1, 2, 3, 4, 5, 6), read.await().values())
        buffer.cancel()
        ring.stop()
    }

    @Test
    fun keepsOnlyTheLastFewSecondsAndReportsTheirLength() = runBlocking {
        val mic = newMic()
        // Room for two 1000-sample frames, which is 125 ms at 16 kHz.
        val ring = PreRollRing(mic, this, capacitySamples = 2000)
        ring.start()
        settle()
        (1..5).forEach { mic.emit(frame(it, size = 1000)) }
        settle()

        val channel = Channel<ShortArray>(Channel.UNLIMITED)
        val (samples, detach) = ring.tap(channel)
        detach()
        channel.close()
        val kept = mutableListOf<ShortArray>()
        for (f in channel) kept.add(f)

        assertEquals(2000, samples)
        assertEquals(listOf(4, 5), kept.values())
        ring.stop()
    }

    @Test
    fun keepsNothingWhileMutedOrStopped() = runBlocking {
        val mic = newMic()
        val ring = PreRollRing(mic, this)
        ring.start()
        settle()
        mic.emit(frame(1))
        settle()
        ring.setMuted(true)
        settle()
        // Muted, it lets go of the microphone, as the wake word engine does.
        assertEquals(0, mic.subscriptionCount.value)
        mic.emit(frame(2))
        settle()

        val buffer = DetectionBuffer(ring)
        assertEquals(0, buffer.preRollMs)
        buffer.cancel()

        ring.stop()
        settle()
        assertEquals(0, mic.subscriptionCount.value)
        assertTrue(!ring.isRunning)
    }
}
