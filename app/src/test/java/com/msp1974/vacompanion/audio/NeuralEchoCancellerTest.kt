package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

class NeuralEchoCancellerTest {

    private val frame = NeuralEchoCanceller.FRAME

    /** Like LocalVQE: one hop late, the microphone scaled by [gain]. */
    private class ScalingModel(var gain: Double, var failWith: Int = 0) : HopAdapter.Model {
        var hops = 0
        private var held = ShortArray(256)
        override fun process(mic: ShortArray, ref: ShortArray, out: ShortArray): Int {
            if (failWith != 0) return failWith
            hops++
            for (i in out.indices) out[i] = (held[i] * gain).toInt().toShort()
            held = mic.copyOf()
            return 0
        }
    }

    private class Canary : NeuralEchoCanceller.CrashCanary {
        var armed = 0
        var disarmed = 0
        override fun arm() { armed++ }
        override fun disarm() { disarmed++ }
    }

    private val random = Random(2)

    /** Runs [frames] frames of noise at [level] through, with the reference audible or not. */
    private fun run(n: NeuralEchoCanceller, frames: Int, audible: Boolean, level: Double = 3_000.0): ShortArray {
        val mic = ShortArray(frame)
        val ref = ShortArray(frame)
        val out = ShortArray(frame * frames)
        repeat(frames) { f ->
            for (i in 0 until frame) mic[i] = (random.nextDouble(-1.0, 1.0) * level).toInt().toShort()
            n.process(mic, 0, ref, 0, audible, out, f * frame)
        }
        return out
    }

    @Test
    fun runsOnlyWhilePlayingAndForATailAfter() {
        val model = ScalingModel(0.1)
        val n = NeuralEchoCanceller(model, {})
        run(n, 100, audible = false)
        assertEquals(0, model.hops)
        run(n, 100, audible = true)
        val whilePlaying = model.hops
        assertTrue(whilePlaying > 0)
        run(n, NeuralEchoCanceller.TAIL_FRAMES + 50, audible = false)
        // Runs through the tail, then stops.
        val tailHops = model.hops - whilePlaying
        assertTrue("tail hops $tailHops", tailHops in (NeuralEchoCanceller.TAIL_FRAMES * frame / 256 - 2)..(NeuralEchoCanceller.TAIL_FRAMES * frame / 256 + 2))
    }

    @Test
    fun keepsGoingWhileItTakesTheEchoOut() {
        val n = NeuralEchoCanceller(ScalingModel(0.1), {}) // 20 dB
        run(n, 200, audible = false)
        run(n, NeuralEchoCanceller.WINDOW_FRAMES * (NeuralEchoCanceller.BAD_WINDOWS + 2), audible = true)
        assertFalse(n.fellBack)
    }

    @Test
    fun fallsBackWhenItTakesLittleOutOverSeveralStretches() {
        val n = NeuralEchoCanceller(ScalingModel(0.9), {}) // under 1 dB
        run(n, 200, audible = false, level = 30.0) // a quiet room
        run(n, NeuralEchoCanceller.WINDOW_FRAMES * (NeuralEchoCanceller.BAD_WINDOWS - 1) + 10, audible = true)
        assertFalse(n.fellBack)
        run(n, NeuralEchoCanceller.WINDOW_FRAMES, audible = true)
        assertTrue(n.fellBack)
        assertNotNull(n.fallbackReason)
    }

    @Test
    fun aMicrophoneWithNoEchoLeftIsNotAFailure() {
        // Taking nothing out is fine when what is left is the room's own level.
        val n = NeuralEchoCanceller(ScalingModel(1.0), {})
        run(n, 300, audible = false, level = 3_000.0)
        run(n, NeuralEchoCanceller.WINDOW_FRAMES * (NeuralEchoCanceller.BAD_WINDOWS + 1), audible = true, level = 3_000.0)
        assertFalse(n.fellBack)
    }

    @Test
    fun aModelErrorFallsBackAndPassesTheMicrophoneThrough() {
        val model = ScalingModel(0.0, failWith = -3)
        val n = NeuralEchoCanceller(model, {})
        val out = run(n, 20, audible = true)
        assertTrue(n.fellBack)
        // Passed through (30 ms late), not silenced.
        assertTrue(out.copyOfRange(HopAdapter.LATENCY, out.size).any { it.toInt() != 0 })
    }

    @Test
    fun quietLeftoversAreTurnedDown() {
        val n = NeuralEchoCanceller(ScalingModel(0.05), {}) // -26 dB, leaving about -46 dBFS from -20
        val out = run(n, 60, audible = true, level = 3_000.0)
        val late = out.copyOfRange(30 * frame, 60 * frame)
        val peak = late.maxOf { kotlin.math.abs(it.toInt()) }
        // 3000 x 0.05 = 150, then -30 dB: under 10.
        assertTrue("peak $peak", peak < 10)
    }

    @Test
    fun loudOutputHoldsTheGateOpen() {
        val n = NeuralEchoCanceller(ScalingModel(1.0), {})
        val out = run(n, 60, audible = true, level = 20_000.0)
        val late = out.copyOfRange(30 * frame, 60 * frame)
        assertTrue(late.maxOf { kotlin.math.abs(it.toInt()) } > 10_000)
    }

    @Test
    fun theCrashCanaryIsArmedWhenItFirstRunsAndClearedWhenClosed() {
        val canary = Canary()
        val n = NeuralEchoCanceller(ScalingModel(0.1), {}, canary = canary)
        run(n, 10, audible = false)
        assertEquals(0, canary.armed)
        run(n, 10, audible = true)
        assertEquals(1, canary.armed)
        n.close()
        assertEquals(1, canary.disarmed)
    }

    @Test
    fun timingsAreReportedPerHop() {
        val n = NeuralEchoCanceller(ScalingModel(0.1), {})
        assertEquals(null, n.takeTimings())
        run(n, 50, audible = true)
        val t = n.takeTimings()
        assertNotNull(t)
        assertTrue(t!!.hops > 20)
        assertTrue(t.p95CpuMs >= 0.0)
        assertEquals(null, n.takeTimings())
    }
}
