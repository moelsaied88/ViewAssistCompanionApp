package com.msp1974.vacompanion.players

import kotlin.math.sqrt

/** One reply, PCM16 LE. Only coarse mouth positions survive each 40 ms window.
 * Use the playback head, not arrival times: a whole sentence can arrive in a burst. */
internal class PipLevels(rate: Int, channels: Int) {
    private val stride = 2 * channels.coerceIn(1, 8)
    private val window = (rate / 25).coerceAtLeast(1)
    private val levels = ByteArray(512)
    private var frames = 0L
    private var energy = 0L
    private var samples = 0

    @Synchronized fun append(data: ByteArray) {
        var offset = 0
        while (offset <= data.size - stride) {
            val index = (frames / window % levels.size).toInt()
            val position = (frames % window).toInt()
            if (position % 4 == 0) {
                val value = (data[offset].toInt() and 255) or (data[offset + 1].toInt() shl 8)
                energy += value * value
                samples++
            }
            val step = minOf(4 - position % 4, window - position, (data.size - offset) / stride)
            offset += step * stride
            frames += step
            if (position + step == window || offset > data.size - stride) {
                val rms = sqrt(energy.toDouble() / samples)
                levels[index] = (sqrt((rms - 100).coerceAtLeast(0.0) / 55) + 0.5).toInt().coerceAtMost(10).toByte()
            }
            if (position + step == window) {
                samples = 0
                energy = 0
            }
        }
    }

    @Synchronized fun at(head: Long): Int {
        if (head <= 0 || head >= frames) return 0
        val bucket = head / window
        if ((frames - 1) / window - bucket >= levels.size) return 0
        return levels[(bucket % levels.size).toInt()].toInt()
    }
}
