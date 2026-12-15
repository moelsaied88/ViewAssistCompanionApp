package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test

class MusicEchoTest {
    private val echo = MusicEcho()
    private val rng = Random(700)
    private fun noise(size: Int = 1280, amp: Int = 8000) = ShortArray(size) { rng.nextInt(-amp, amp).toShort() }
    private val track = noise(1280 * 64)
    private fun speaker(k: Int) = track.copyOfRange(k * 1280, (k + 1) * 1280)
    private fun copy(k: Int, lag: Int = 64) = ShortArray(1280) {
        (track.getOrElse(k * 1280 + it - lag) { 0 } / 2).toShort()
    }

    @Test fun wakeAndPrerollStayBitExactEvenWhenEchoIsStrong() {
        repeat(25) { k ->
            val original = copy(k)
            val out = original.copyOf()
            val report = echo.filter(out, speaker(k), k * 80L, 13, command = false)
            assertArrayEquals(original, out)
            if (k == 24) {
                val stats = checkNotNull(report)
                assertEquals(0, stats.reducedBlocks)
                assertEquals(100, stats.maxCorrelationPct)
                assertEquals(stats.beforeDb, stats.afterDb)
            }
        }
    }

    @Test fun stableEchoIsReducedWithoutIncreasingOrInvertingAnySample() {
        var report: MusicEcho.Report? = null
        repeat(25) { k ->
            val original = copy(k)
            val out = original.copyOf()
            report = echo.filter(out, speaker(k), k * 80L, 13, command = true)
            if (k == 0) assertArrayEquals(original, out)
            for (i in out.indices) {
                assertTrue(abs(out[i].toInt()) <= abs(original[i].toInt()))
                assertTrue(out[i] * original[i] >= 0)
            }
            assertFalse(echo.recentForeground(k * 80L))
        }
        val stats = checkNotNull(report)
        assertEquals(24, stats.reducedBlocks)
        assertEquals(100, stats.maxCorrelationPct)
        assertTrue(stats.beforeDb - stats.afterDb >= 4)
    }

    @Test fun independentSoundIsBitExactAndEvidenceExpires() {
        repeat(32) { k ->
            val original = noise(amp = if (k < 30) 250 else 4000)
            val out = original.copyOf()
            echo.filter(out, speaker(k), k * 80L, 1, command = false)
            assertArrayEquals(original, out)
            assertEquals(k == 31, echo.recentForeground(k * 80L))
        }
        assertFalse(echo.recentForeground(31 * 80L - 1))
        assertFalse(echo.recentForeground(31 * 80L + 721))
        echo.reset()
        assertFalse(echo.recentForeground(31 * 80L))
    }

    @Test fun strongerMusicIsNotANearbyVoice() {
        repeat(44) { k ->
            val amp = if (k < 30) 400 else 8000
            echo.filter(noise(amp = amp / 2), noise(amp = amp), k * 80L, 1, command = false)
            assertFalse(echo.recentForeground(k * 80L))
        }
    }

    @Test fun noSubtractionForPartialEchoOrMixedSpeech() {
        repeat(28) { k ->
            val original = copy(k)
            val speech = noise()
            if (k > 0) for (i in 640 until 1280) original[i] = speech[i]
            val out = original.copyOf()
            echo.filter(out, speaker(k), k * 80L, 13, command = true)
            assertArrayEquals(original, out)
        }
    }

    @Test fun changedRouteGapMuteClippingOrBadFramesRequireFreshEvidence() {
        for (case in 0..6) {
            echo.reset()
            repeat(33) { k ->
                val out = noise(amp = if (k < 30) 250 else 4000)
                echo.filter(out, speaker(k), k * 80L, 13, command = false)
            }
            assertTrue(echo.recentForeground(2640L))
            when (case) {
                0 -> echo.filter(noise(), speaker(33), 2640L, 14, command = false)
                1 -> echo.filter(noise(), speaker(33), 2890L, 13, command = false)
                2 -> echo.filter(noise(), ShortArray(1280), 2640L, 13, command = false)
                3 -> echo.filter(ShortArray(1280) { Short.MIN_VALUE }, speaker(33), 2640L, 13, command = false)
                4 -> echo.filter(noise(1279), speaker(33), 2640L, 13, command = false)
                5 -> echo.filter(noise(), ShortArray(1), 2640L, 13, command = false)
                else -> echo.reset()
            }
            assertFalse(echo.recentForeground(2890L))
        }
    }

    @Test fun changingDelayDoesNotEngageFilter() {
        repeat(9) { k ->
            val original = copy(k, 40 + 10 * k)
            val out = original.copyOf()
            echo.filter(out, speaker(k), k * 80L, 1, command = true)
            assertArrayEquals(original, out)
        }
    }
}
