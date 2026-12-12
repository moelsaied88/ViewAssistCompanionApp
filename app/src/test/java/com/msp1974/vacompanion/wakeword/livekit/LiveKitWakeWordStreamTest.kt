package com.msp1974.vacompanion.wakeword.livekit

import com.msp1974.vacompanion.wakeword.livekit.LiveKitWakeWordStream.Companion.FRAME_SAMPLES
import com.msp1974.vacompanion.wakeword.livekit.LiveKitWakeWordStream.Companion.WARMUP_FRAMES
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveKitWakeWordStreamTest {

    /**
     * Stands in for the ONNX model: a float state that sums the audio, an int64 step counter, and
     * a score taken from the first sample of each chunk. Records every call.
     */
    private class FakeSession : LiveKitModelSession {
        val chunks = mutableListOf<FloatArray>()
        val inputStates = mutableListOf<Map<String, StateTensor>>()
        val outputStates = mutableListOf<Map<String, StateTensor>>()
        var closed = false

        override fun initialState(): Map<String, StateTensor> = mapOf(
            "acc" to StateTensor.zeros(longArrayOf(1, 2), isLong = false),
            "step" to StateTensor.zeros(longArrayOf(1), isLong = true),
        )

        override fun step(chunk: FloatArray, state: Map<String, StateTensor>): LiveKitStepResult {
            chunks.add(chunk.copyOf())
            inputStates.add(state)
            val acc = state.getValue("acc").floats!!
            val step = state.getValue("step").longs!!
            val next = mapOf(
                "acc" to StateTensor.ofFloats(longArrayOf(1, 2), floatArrayOf(acc[0] + chunk.sum(), chunk[0])),
                "step" to StateTensor.ofLongs(longArrayOf(1), longArrayOf(step[0] + 1)),
            )
            outputStates.add(next)
            return LiveKitStepResult(chunk[0], next)
        }

        override fun close() {
            closed = true
        }
    }

    private fun steps(state: Map<String, StateTensor>) = state.getValue("step").longs!![0]

    private fun ramp(size: Int, start: Int = 0) = FloatArray(size) { (start + it).toFloat() }

    // ---- warm-up

    @Test
    fun warmsUpOnTwentyFiveFramesOfSilenceFromZeroState() {
        val session = FakeSession()
        LiveKitWakeWordStream(session)

        assertEquals(WARMUP_FRAMES, session.chunks.size)
        assertTrue(session.chunks.all { it.size == FRAME_SAMPLES && it.all { s -> s == 0f } })
        assertEquals(0L, steps(session.inputStates.first()))
        assertArrayEquals(floatArrayOf(0f, 0f), session.inputStates.first().getValue("acc").floats!!, 0f)
        assertEquals(WARMUP_FRAMES.toLong(), steps(session.outputStates.last()))
    }

    @Test
    fun warmUpCountCanBeChanged() {
        val session = FakeSession()
        LiveKitWakeWordStream(session, warmupFrames = 3)
        assertEquals(3, session.chunks.size)
    }

    // ---- chunking

    @Test
    fun unevenFeedsAreCutIntoWholeFrames() {
        val session = FakeSession()
        val stream = LiveKitWakeWordStream(session, warmupFrames = 0)

        assertNull(stream.feed(ramp(1000)))
        assertEquals(0, session.chunks.size)
        assertEquals(1000, stream.pendingSamples)

        assertEquals(0f, stream.feed(ramp(500, start = 1000))!!, 0f)
        assertEquals(1, session.chunks.size)
        assertArrayEquals(ramp(FRAME_SAMPLES), session.chunks[0], 0f)
        assertEquals(220, stream.pendingSamples)

        // 220 pending + 2340 = exactly two frames, continuing the same sequence.
        stream.feed(ramp(2340, start = 1500))
        assertEquals(3, session.chunks.size)
        assertArrayEquals(ramp(FRAME_SAMPLES, start = FRAME_SAMPLES), session.chunks[1], 0f)
        assertArrayEquals(ramp(FRAME_SAMPLES, start = 2 * FRAME_SAMPLES), session.chunks[2], 0f)
        assertEquals(0, stream.pendingSamples)
    }

    @Test
    fun feedsThatCompleteNoFrameReturnNull() {
        val stream = LiveKitWakeWordStream(FakeSession(), warmupFrames = 0)
        assertNull(stream.feed(FloatArray(0)))
        assertNull(stream.feed(FloatArray(FRAME_SAMPLES - 1)))
        assertEquals(0f, stream.feed(FloatArray(1))!!, 0f)
    }

    @Test
    fun aFeedReturnsTheHighestScoreAmongTheFramesItCompleted() {
        val stream = LiveKitWakeWordStream(FakeSession(), warmupFrames = 0)
        val audio = FloatArray(3 * FRAME_SAMPLES)
        audio[0] = 0.2f
        audio[FRAME_SAMPLES] = 0.9f
        audio[2 * FRAME_SAMPLES] = 0.4f
        assertEquals(0.9f, stream.feed(audio)!!, 0f)
    }

    // ---- state

    @Test
    fun eachStepGetsTheStateTheLastStepReturned() {
        val session = FakeSession()
        val stream = LiveKitWakeWordStream(session, warmupFrames = 2)
        stream.feed(FloatArray(3 * FRAME_SAMPLES) { 0.5f })

        assertEquals(5, session.chunks.size)
        for (i in 1 until session.inputStates.size) {
            assertSame(session.outputStates[i - 1], session.inputStates[i])
        }
        assertEquals(5L, steps(session.outputStates.last()))
        assertEquals(3 * FRAME_SAMPLES * 0.5f, session.outputStates.last().getValue("acc").floats!![0], 1e-3f)
    }

    @Test
    fun resetGoesBackToTheWarmStateAndDropsPendingAudio() {
        val session = FakeSession()
        val stream = LiveKitWakeWordStream(session)
        val warm = session.outputStates.last()

        stream.feed(FloatArray(FRAME_SAMPLES + 300) { 0.25f })
        assertEquals(300, stream.pendingSamples)

        stream.reset()
        assertEquals(0, stream.pendingSamples)

        stream.feed(FloatArray(FRAME_SAMPLES) { 0.75f })
        assertSame(warm, session.inputStates.last())
        // The new frame holds only audio fed after the reset.
        assertTrue(session.chunks.last().all { it == 0.75f })
    }

    // ---- input format

    @Test
    fun pcm16IsScaledByOneOver32768() {
        val session = FakeSession()
        val stream = LiveKitWakeWordStream(session, warmupFrames = 0)
        val pcm = ShortArray(FRAME_SAMPLES)
        pcm[0] = 16384
        pcm[1] = Short.MIN_VALUE
        pcm[2] = Short.MAX_VALUE
        pcm[3] = (-1).toShort()

        assertEquals(0.5f, stream.feed(pcm)!!, 0f)
        val chunk = session.chunks.single()
        assertEquals(0.5f, chunk[0], 0f)
        assertEquals(-1f, chunk[1], 0f)
        assertEquals(32767f / 32768f, chunk[2], 0f)
        assertEquals(-1f / 32768f, chunk[3], 0f)
    }

    @Test
    fun zeroStateTensorsTakeTheModelsTypeAndFixOpenDimensions() {
        val floats = StateTensor.zeros(longArrayOf(-1, 3, 2), isLong = false)
        assertFalse(floats.isLong)
        assertArrayEquals(longArrayOf(1, 3, 2), floats.shape)
        assertEquals(6, floats.floats!!.size)

        val longs = StateTensor.zeros(longArrayOf(1), isLong = true)
        assertTrue(longs.isLong)
        assertArrayEquals(longArrayOf(0), longs.longs!!)
    }

    @Test
    fun closingTheStreamClosesTheSession() {
        val session = FakeSession()
        LiveKitWakeWordStream(session, warmupFrames = 0).close()
        assertTrue(session.closed)
    }
}
