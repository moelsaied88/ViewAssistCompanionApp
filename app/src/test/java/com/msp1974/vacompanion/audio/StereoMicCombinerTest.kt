package com.msp1974.vacompanion.audio

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class StereoMicCombinerTest {

    private val rate = 16000

    /** A speech-like signal: a few tones with a slowly varying envelope. */
    private fun voice(n: Int, amplitude: Double): Double {
        val t = n.toDouble() / rate
        val env = 0.6 + 0.4 * sin(2 * PI * 3 * t)
        return amplitude * env * (sin(2 * PI * 220 * t) + 0.5 * sin(2 * PI * 660 * t + 1) + 0.3 * sin(2 * PI * 1400 * t + 2)) / 1.8
    }

    /** Interleaves [frames] stereo frames made by [left] and [right] from sample index [from]. */
    private fun stereo(from: Int, frames: Int, left: (Int) -> Double, right: (Int) -> Double): ShortArray {
        val out = ShortArray(frames * 2)
        for (i in 0 until frames) {
            out[2 * i] = left(from + i).toInt().coerceIn(-32768, 32767).toShort()
            out[2 * i + 1] = right(from + i).toInt().coerceIn(-32768, 32767).toShort()
        }
        return out
    }

    @Test
    fun givesOneMonoSamplePerStereoFrame() {
        val combiner = StereoMicCombiner()
        val out = combiner.combine(ShortArray(1280 * 2), 1280)
        assertEquals(1280, out.size)
        // A read that isn't a whole number of 10 ms frames still comes out the same length.
        assertEquals(1000, combiner.combine(ShortArray(1000 * 2), 1000).size)
    }

    @Test
    fun theSameSignalOnBothChannelsComesOutUnchanged() {
        val combiner = StereoMicCombiner()
        val input = stereo(0, 1280, { voice(it, 8000.0) }, { voice(it, 8000.0) })
        val out = combiner.combine(input, 1280)
        val expected = ShortArray(1280) { input[2 * it] }
        assertArrayEquals(expected, out)
        assertTrue(combiner.takeStats().contains("identical channels 100%"))
    }

    @Test
    fun aDeadMicrophoneDropsOut() {
        val combiner = StereoMicCombiner()
        var pos = 0
        repeat(20) {
            combiner.combine(stereo(pos, 1280, { 0.0 }, { voice(it, 8000.0) }), 1280)
            pos += 1280
        }
        assertTrue("weight of the dead channel ${combiner.weight0}", combiner.weight0 < 0.01f)
    }

    @Test
    fun theChannelThatHearsTheSpeakerBetterCountsForMore() {
        val combiner = StereoMicCombiner()
        val random = Random(1)
        var pos = 0
        // Some quiet first, so each channel learns its noise floor.
        repeat(10) {
            combiner.combine(stereo(pos, 1280, { random.nextDouble(-40.0, 40.0) }, { random.nextDouble(-40.0, 40.0) }), 1280)
            pos += 1280
        }
        assertEquals(0.5f, combiner.weight0, 0.01f)
        // Channel 0 hears the voice 12 dB louder over the same noise.
        repeat(20) {
            combiner.combine(stereo(pos, 1280,
                { voice(it, 8000.0) + random.nextDouble(-40.0, 40.0) },
                { voice(it, 2000.0) + random.nextDouble(-40.0, 40.0) }), 1280)
            pos += 1280
        }
        assertTrue("weight of the better channel ${combiner.weight0}", combiner.weight0 > 0.75f)
    }

    @Test
    fun findsTheDelayBetweenTheMicrophonesAndLinesThemUp() {
        val combiner = StereoMicCombiner()
        val random = Random(2)
        val delay = 3
        // Broadband "speech" (noise bursts, 200 ms on, 200 ms off) reaches channel 1 three samples
        // after channel 0.
        val source = DoubleArray(41 * 1280 + 16) {
            val loud = (it / 3200) % 2 == 0
            random.nextDouble(-1.0, 1.0) * if (loud) 6000.0 else 20.0
        }
        var pos = 16
        repeat(40) {
            combiner.combine(stereo(pos, 1280, { source[it] }, { source[it - delay] }), 1280)
            pos += 1280
        }
        assertEquals(delay, combiner.lag)
        // Lined up, the two add to the original signal (delayed by the lag), with no comb filtering.
        val out = combiner.combine(stereo(pos, 1280, { source[it] }, { source[it - delay] }), 1280)
        for (n in 100 until 1280) {
            assertEquals(source[pos + n - delay], out[n].toDouble(), 1.0)
        }
    }

    @Test
    fun theMixIsHeldWhileTheDeviceIsPlaying() {
        val combiner = StereoMicCombiner()
        val random = Random(3)
        var pos = 0
        repeat(10) {
            combiner.combine(stereo(pos, 1280, { random.nextDouble(-40.0, 40.0) }, { random.nextDouble(-40.0, 40.0) }), 1280)
            pos += 1280
        }
        // The device's own speaker, louder on channel 1, while the echo canceller has a reference.
        repeat(20) {
            combiner.combine(stereo(pos, 1280,
                { voice(it, 1000.0) + random.nextDouble(-40.0, 40.0) },
                { voice(it, 8000.0) + random.nextDouble(-40.0, 40.0) }), 1280, hold = true)
            pos += 1280
        }
        assertEquals(0.5f, combiner.weight0, 0.01f)
    }
}
