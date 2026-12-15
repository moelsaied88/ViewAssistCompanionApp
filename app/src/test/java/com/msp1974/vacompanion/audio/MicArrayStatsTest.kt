package com.msp1974.vacompanion.audio

import org.junit.Assert.assertEquals
import org.junit.Test
import kotlin.random.Random

class MicArrayStatsTest {
    private val x = ShortArray(1024) { if (it % 2 == 0) 400 else -400 }
    private val y = ShortArray(1024) { if (it % 4 < 2) 1000 else -1000 }
    private fun mix(vararg lanes: ShortArray) =
        ShortArray(lanes.size * lanes[0].size) { lanes[it % lanes.size][it / lanes.size] }

    @Test fun copiesOnAllLanes() {
        for (n in listOf(2, 4, 6, 8)) {
            val result = MicArrayStats.measure(mix(*Array(n) { x }), n)
            assertEquals(List(n) { 1 }, result.groups)
            assertEquals(1, result.rank)
        }
    }

    @Test fun twoSignalsWithDuplicatesAndPadding() {
        val silent = ShortArray(1024)
        val result = MicArrayStats.measure(mix(x, y, x, y, silent, silent), 6)
        assertEquals(listOf(1, 2, 1, 2, 0, 0), result.groups)
        assertEquals(2, result.rank)
    }

    @Test fun noSignalInSilenceConstantOrTinyNoise() {
        val result = MicArrayStats.measure(mix(ShortArray(1024), ShortArray(1024) { 8000 },
            ShortArray(1024) { (it % 2).toShort() }, ShortArray(1024) { -32768 }), 4)
        assertEquals(List(4) { 0 }, result.groups)
        assertEquals(0, result.rank)
    }

    @Test fun invertedAndScaledCopyWithOffset() {
        val result = MicArrayStats.measure(mix(x, ShortArray(1024) { (2 - 3 * x[it]).toShort() }), 2)
        assertEquals(listOf(1, 2), result.groups)
        assertEquals(1, result.rank)
    }

    @Test fun fullScale() {
        val loud = ShortArray(1024) { if (it % 2 == 0) Short.MIN_VALUE else Short.MAX_VALUE }
        assertEquals(listOf(0, 0), MicArrayStats.measure(mix(loud, loud), 2).levels)
    }

    @Test fun delayedCopy() {
        val rng = Random(12)
        val one = ShortArray(1024) { rng.nextInt(-5000, 5000).toShort() }
        val two = ShortArray(1024) { if (it >= 57) one[it - 57] else 0 }
        assertEquals(1000, MicArrayStats.peakCorrelation(mix(one, two), 80))
        assertEquals(1000, MicArrayStats.peakCorrelation(mix(two, one), 80))
        assertEquals(0, MicArrayStats.peakCorrelation(ShortArray(2048), 80))
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectIncompleteFrames() { MicArrayStats.measure(ShortArray(1025), 4) }
}
