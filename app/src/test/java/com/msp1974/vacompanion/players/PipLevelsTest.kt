package com.msp1974.vacompanion.players

import org.junit.Assert.*
import org.junit.Test

class PipLevelsTest {
    private fun pcm(value: Int, n: Int = 960) =
        ByteArray(n * 2) { if (it % 2 == 0) value.toByte() else (value shr 8).toByte() }

    @Test fun silenceAndPausesFollowPlayedFrames() {
        val p = PipLevels(24000, 1)
        p.append(pcm(1200) + pcm(45) + pcm(-5500))
        assertEquals(0, p.at(0))
        assertTrue(p.at(30) in 1..8)
        assertEquals(0, p.at(960))
        assertEquals(10, p.at(1920))
        assertEquals(0, p.at(2880))
    }

    @Test fun stereoAndSplitWritesKeepTheirFrameIndex() {
        val p = PipLevels(22050, 2)
        p.append(pcm(-32768, 46))
        p.append(pcm(-32768, 1718))
        p.append(pcm(0, 1764))
        assertEquals(10, p.at(881))
        assertEquals(0, p.at(882))
    }

    @Test fun replacementAndOverwrittenFramesCannotLeak() {
        val p = PipLevels(24000, 1)
        val chunk = pcm(4200)
        repeat(513) { p.append(chunk) }
        assertEquals(0, p.at(100))
        assertTrue(p.at(512L * 960) > 0)
        assertEquals(0, PipLevels(24000, 1).at(100))
    }
}
