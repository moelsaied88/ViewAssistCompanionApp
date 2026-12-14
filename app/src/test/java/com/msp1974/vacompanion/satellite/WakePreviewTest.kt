package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import org.junit.Assert.*
import org.junit.Test

class WakePreviewTest {
    private val close = WakeLevels(-26f, -55f)
    private val music = WakeLevels(-27f, -34f)
    private val steady = WakeLevels(-24f, -25f)
    private val weak = WakeLevels(-44f, -63f)

    @Test fun earlyGlowRequiresStrongLocalEvidence() {
        assertTrue(WakePreview.show(true, false, true, false, close, close))
        assertTrue(WakePreview.show(true, false, true, true, close, close))
        assertFalse(WakePreview.show(true, false, true, true, close, steady))
        assertFalse(WakePreview.show(true, false, true, false, weak, close))
        assertFalse(WakePreview.show(true, true, true, false, close, close))
        assertFalse(WakePreview.show(true, false, false, false, close, close))
        assertFalse(WakePreview.show(false, false, true, false, close, close))
    }

    @Test fun playbackReliefNeedsForegroundBeforeAndAfterCancellation() {
        assertEquals(-29f, music.voteDbfs(true)!!, .01f)
        assertEquals(-27f, WakePreview.vote(music, close, true)!!, .01f)
        assertEquals(music.voteDbfs(true), WakePreview.vote(music, steady, true))
        assertEquals(steady.voteDbfs(true), WakePreview.vote(steady, close, true))
        assertEquals(music.voteDbfs(false), WakePreview.vote(music, close, false))
        assertNull(WakePreview.vote(WakeLevels(null, null), close, true))
        for (db in 0..30) {
            val raw = WakeLevels(-26f, -26f-db)
            val vote = WakePreview.vote(raw, close, true)!!
            assertTrue(vote <= -26f)
            assertTrue(vote - raw.voteDbfs(true)!! in 0f..2f)
        }
    }

    @Test fun mutedOrDisconnectedDuringVote() {
        assertFalse(WakePreview.mayStream(true, true, true, true))
        assertFalse(WakePreview.mayStream(true, true, false, false))
        assertFalse(WakePreview.mayStream(false, true, false, true))
        assertTrue(WakePreview.mayStream(true, true, false, true))
    }

    @Test fun onlyTheWinnerKeepsGlowing() {
        val changes = mutableListOf<Boolean>()
        val signal = ListeningIndicator { changes.add(it) }
        signal.update(WakePreview.OWNER, true)
        signal.update(7, true)
        signal.update(WakePreview.OWNER, false)
        assertEquals(listOf(true), changes)
        signal.update(7, false)
        signal.update(WakePreview.OWNER, true)
        signal.update(WakePreview.OWNER, false)
        assertEquals(listOf(true, false, true, false), changes)
    }
}
