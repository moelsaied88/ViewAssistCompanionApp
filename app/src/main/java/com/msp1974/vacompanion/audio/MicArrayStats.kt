package com.msp1974.vacompanion.audio

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Numeric diagnostics only. Rank is evidence of different waveforms, never of physical sensors. */
internal object MicArrayStats {
    data class Result(val levels: List<Int>, val groups: List<Int>, val rank: Int) {
        override fun toString() =
            "db=${levels.joinToString(",")} groups=${groups.joinToString(",")} rank=$rank"
    }

    // Remove DC. Zero group means too quiet to decide (less than 2 PCM counts RMS).
    // Positive group numbers denote one-based indices of the first exact digital copy.
    fun measure(data: ShortArray, channels: Int): Result {
        require(channels in 2..8 && data.size % channels == 0 && data.size / channels >= 2)
        val frames = data.size / channels
        val sums = DoubleArray(channels)
        val gram = Array(channels) { DoubleArray(channels) }
        for (base in data.indices step channels) {
            for (i in sums.indices) {
                val x = data[base + i].toDouble()
                sums[i] += x
                for (j in 0..i) gram[i][j] += x * data[base + j]
            }
        }
        val rms = DoubleArray(channels) { i ->
            sqrt(((gram[i][i] - sums[i] * sums[i] / frames) / frames).coerceAtLeast(0.0))
        }
        val groups = List(channels) { i ->
            if (rms[i] < 2) 0 else 1 + (0..i).first { j ->
                sums[i] == sums[j] && gram[i][i] == gram[j][j] && gram[i][j] == gram[i][i]
            }
        }
        for (i in sums.indices) for (j in 0..i) {
            val c = if (groups[i] == 0 || groups[j] == 0) 0.0 else
                (gram[i][j] - sums[i] * sums[j] / frames) / frames / rms[i] / rms[j]
            gram[i][j] = c
            gram[j][i] = c
        }
        // Pivoted Cholesky on the correlation matrix. Discard residuals below 1% power.
        var rank = 0
        val row = DoubleArray(channels)
        while (rank < channels) {
            val pivot = sums.indices.maxBy { gram[it][it] }
            val power = gram[pivot][pivot]
            if (power < 0.01) break
            for (i in sums.indices) row[i] = gram[i][pivot] / sqrt(power)
            for (i in sums.indices) for (j in sums.indices) gram[i][j] -= row[i] * row[j]
            rank++
        }
        return Result(rms.map { (20 * log10(it.coerceAtLeast(0.004) / 32768)).roundToInt() }, groups, rank)
    }

    /** Two mono recorders can start in different buffers. Check for delayed copies as well. */
    fun peakCorrelation(pair: ShortArray, maxLag: Int): Int {
        val n = pair.size / 2
        require(pair.size % 2 == 0 && maxLag in 0..n / 3 && n > 1)
        var best = 0.0
        for (lag in -maxLag..maxLag) {
            var x = 0.0
            var y = 0.0
            var xx = 0.0
            var yy = 0.0
            var xy = 0.0
            val count = n - abs(lag)
            var a = maxOf(-lag, 0) * 2
            var b = maxOf(lag, 0) * 2 + 1
            repeat(count) {
                val u = pair[a].toDouble()
                val v = pair[b].toDouble()
                x += u
                y += v
                xx += u * u
                yy += v * v
                xy += u * v
                a += 2
                b += 2
            }
            val px = xx - x * x / count
            val py = yy - y * y / count
            if (px >= 4 * count && py >= 4 * count) {
                best = maxOf(best, abs(xy - x * y / count) / sqrt(px * py))
            }
        }
        return (1000 * best).roundToInt()
    }
}
