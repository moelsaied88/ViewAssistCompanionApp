package com.msp1974.vacompanion.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class HopAdapterTest {

    private val frame = 160
    private val hop = 256

    /** Like LocalVQE: its output is the hop before (here, scaled by [scale]) and it notes each call. */
    private class FakeModel(val scale: Int = 1, val failOnCall: Int = -1) : HopAdapter.Model {
        val calls = mutableListOf<Pair<Short, Short>>()
        private var held: ShortArray? = null
        override fun process(mic: ShortArray, ref: ShortArray, out: ShortArray): Int {
            calls.add(mic[0] to ref[0])
            if (calls.size == failOnCall) return -7
            val before = held ?: ShortArray(mic.size)
            for (i in out.indices) out[i] = (before[i] * scale).toShort()
            held = mic.copyOf()
            return 0
        }
    }

    /** Runs [frames] frames of a ramp (sample t = t + 1) through, with the model per frame. */
    private fun run(adapter: HopAdapter, frames: Int, model: (Int) -> HopAdapter.Model?): Pair<ShortArray, ShortArray> {
        val out = ShortArray(frames * frame)
        val raw = ShortArray(frames * frame)
        val mic = ShortArray(frames * frame) { ((it + 1) % 30_000).toShort() }
        val ref = ShortArray(frames * frame) { (-((it + 1) % 30_000)).toShort() }
        for (f in 0 until frames) {
            adapter.process(mic, f * frame, ref, f * frame, model(f), out, f * frame, raw, f * frame)
        }
        return out to raw
    }

    private fun delayedRamp(n: Int, delay: Int) = ShortArray(n) { if (it < delay) 0 else ((it - delay + 1) % 30_000).toShort() }

    @Test
    fun latencyIsThirtyMilliseconds() {
        val adapter = HopAdapter(frame, hop)
        assertEquals(224, adapter.prefill)
        assertEquals(HopAdapter.LATENCY, adapter.latency)
    }

    @Test
    fun passesThroughThirtyMillisecondsLateWithoutAModel() {
        val (out, raw) = run(HopAdapter(), 50) { null }
        assertArrayEquals(delayedRamp(out.size, 480), out)
        assertArrayEquals(out, raw)
    }

    @Test
    fun modelOutputHasTheSameLatency() {
        val model = FakeModel()
        val (out, raw) = run(HopAdapter(), 50) { model }
        assertArrayEquals(delayedRamp(out.size, 480), out)
        assertArrayEquals(out, raw)
    }

    @Test
    fun switchingTheModelInAndOutKeepsTheStreamContinuous() {
        val model = FakeModel()
        val (out, _) = run(HopAdapter(), 100) { f -> if ((f / 17) % 2 == 1) model else null }
        assertArrayEquals(delayedRamp(out.size, 480), out)
        assertTrue(model.calls.isNotEmpty())
    }

    @Test
    fun modelIsGivenTheHopBeforeWhenItComesBackIn() {
        val model = FakeModel()
        val adapter = HopAdapter()
        // 8 frames = 1280 samples = 5 hops without the model, then the model from frame 8.
        run(adapter, 10) { f -> if (f >= 8) model else null }
        // Frames 8 and 9 complete hop 5 (samples 1280..1535) and hop 6 starts later; hop 5 is
        // preceded by hop 4 (samples 1024..1279), so the first call is hop 4 as a primer.
        assertEquals(1025.toShort() to (-1025).toShort(), model.calls[0])
        assertEquals(1281.toShort() to (-1281).toShort(), model.calls[1])
    }

    @Test
    fun rawIsTheMicrophoneTheOutputWasMadeFrom() {
        val model = FakeModel(scale = 0)
        val (out, raw) = run(HopAdapter(), 30) { model }
        assertTrue(out.all { it.toInt() == 0 })
        assertArrayEquals(delayedRamp(raw.size, 480), raw)
    }

    @Test
    fun aFailedHopPassesThroughAndIsReported() {
        val model = FakeModel(failOnCall = 4)
        val adapter = HopAdapter()
        val mic = ShortArray(frame * 20) { ((it + 1) % 30_000).toShort() }
        val out = ShortArray(frame * 20)
        val raw = ShortArray(frame * 20)
        val codes = (0 until 20).map { f -> adapter.process(mic, f * frame, mic, f * frame, model, out, f * frame, raw, f * frame) }
        assertEquals(1, codes.count { it == -7 })
        assertArrayEquals(delayedRamp(out.size, 480), out)
        // After the failure the model is primed again with the hop before.
        assertTrue(model.calls.size > 4)
    }
}
