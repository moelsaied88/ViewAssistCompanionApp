package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class EchoReferenceTest {

    private val frame = EchoReference.FRAME_SAMPLES

    /** A clock that reads in nanoseconds, moved by whole 10 ms slots. */
    private class FakeClock(var slot: Long = 100) {
        fun read() = slot * 10_000_000L
    }

    private val clock = FakeClock()
    private val ref = EchoReference(clock::read)

    /** Interleaved 16-bit PCM: [frames] frames of [values], one per channel. */
    private fun pcm16(frames: Int, vararg values: Short): ByteBuffer {
        val buf = ByteBuffer.allocate(frames * values.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frames) { values.forEach { buf.putShort(it) } }
        buf.flip()
        return buf
    }

    private fun read(reader: EchoReference.Reader, frames: Int): ShortArray {
        val out = ShortArray(frames * frame)
        reader.read(out, frames)
        return out
    }

    @Test
    fun silenceWhenNothingIsPlaying() {
        val out = read(ref.newReader(), 4)
        assertTrue(out.all { it.toInt() == 0 })
    }

    @Test
    fun aFrameIsReadAtTheSlotItWasPushedIn() {
        val reader = ref.newReader()
        ref.source("test").push(pcm16(frame * 3, 1000), 16_000, 1, EchoReference.Encoding.PCM_16)

        assertTrue(read(reader, 1).all { it.toInt() == 1000 })
        clock.slot += 2
        assertTrue(read(reader, 2).all { it.toInt() == 1000 })
        clock.slot += 1
        assertTrue(read(reader, 1).all { it.toInt() == 0 })
    }

    @Test
    fun theSourcesPositionInItsBufferIsLeftAlone() {
        val buf = pcm16(frame, 1000)
        ref.source("test").push(buf, 16_000, 1, EchoReference.Encoding.PCM_16)
        assertEquals(0, buf.position())
    }

    @Test
    fun fortyEightKilohertzStereoIsMixedDownAndResampled() {
        val reader = ref.newReader()
        // 10 ms at 48 kHz is exactly one 16 kHz frame.
        ref.source("test").push(pcm16(480, 1000, 3000), 48_000, 2, EchoReference.Encoding.PCM_16)
        assertTrue(read(reader, 1).all { it.toInt() == 2000 })
    }

    @Test
    fun anUnevenRateStillMakesWholeFrames() {
        val reader = ref.newReader()
        // A little over 20 ms at 44.1 kHz: two whole frames, and the rest waits for more.
        ref.source("test").push(pcm16(890, 1000), 44_100, 1, EchoReference.Encoding.PCM_16)
        clock.slot += 1
        val out = read(reader, 2)
        assertTrue(out.all { it.toInt() in 999..1001 })
    }

    @Test
    fun floatSamplesAreScaledToSixteenBits() {
        val reader = ref.newReader()
        val buf = ByteBuffer.allocate(frame * 4).order(ByteOrder.LITTLE_ENDIAN)
        repeat(frame) { buf.putFloat(0.5f) }
        buf.flip()
        ref.source("test").push(buf, 16_000, 1, EchoReference.Encoding.PCM_FLOAT)
        assertTrue(read(reader, 1).all { it.toInt() in 16383..16384 })
    }

    @Test
    fun theVolumeIsApplied() {
        val reader = ref.newReader()
        ref.source("test").push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16, gain = 0.25f)
        assertTrue(read(reader, 1).all { it.toInt() == 250 })
    }

    @Test
    fun sourcesPlayingTogetherAreAddedUp() {
        val reader = ref.newReader()
        ref.source("music").push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16)
        ref.source("voice").push(pcm16(frame, 500), 16_000, 1, EchoReference.Encoding.PCM_16)
        assertTrue(read(reader, 1).all { it.toInt() == 1500 })
    }

    @Test
    fun theSameNameGivesTheSameSource() {
        assertTrue(ref.source("music") === ref.source("music"))
    }

    @Test
    fun aFlushDropsWhatWasScheduled() {
        val reader = ref.newReader()
        val source = ref.source("test")
        source.push(pcm16(frame * 5, 1000), 16_000, 1, EchoReference.Encoding.PCM_16)
        source.flush()
        assertTrue(read(reader, 1).all { it.toInt() == 0 })
    }

    @Test
    fun aSourceThatFellBehindRestartsAtTheCurrentSlot() {
        val reader = ref.newReader()
        val source = ref.source("test")
        source.push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16)
        clock.slot += 50
        source.push(pcm16(frame, 2000), 16_000, 1, EchoReference.Encoding.PCM_16)
        assertTrue(read(reader, 1).all { it.toInt() == 2000 })
    }

    @Test
    fun theReaderGivesOneFramePerCaptureFrameAndCatchesUpWhenFarBehind() {
        val reader = ref.newReader()
        val source = ref.source("test")
        read(reader, 1) // reader at slot 100
        clock.slot = 200
        // Far behind: jumps to the clock rather than reading slot 101.
        source.push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16) // slot 200
        assertTrue(read(reader, 1).all { it.toInt() == 1000 })
    }

    @Test
    fun theReaderNeverRunsAheadOfTheClock() {
        val reader = ref.newReader()
        read(reader, 8) // slots 93..100
        // A burst read at the same moment must not take slots after 100: they'd come after
        // their echo.
        ref.source("test").push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16) // slot 100
        val out = read(reader, 8)
        assertTrue(out.copyOfRange(7 * frame, 8 * frame).all { it.toInt() == 1000 })
    }

    @Test
    fun readReportsHowManyFramesHadAudio() {
        val reader = ref.newReader()
        ref.source("test").push(pcm16(frame, 1000), 16_000, 1, EchoReference.Encoding.PCM_16)
        assertEquals(1, reader.read(ShortArray(4 * frame), 4))
    }
}
