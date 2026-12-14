package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceEventPolicyTest {
    @Test
    fun ignoresDisabledAndRingingDevicesRegardlessOfVoiceAndMusic() {
        for (mask in 0..7) {
            val speaking = mask and 1 != 0
            val responding = mask and 2 != 0
            val music = mask and 4 != 0
            assertEquals(WaveAction.OFF, VoiceEventPolicy.wave(false, false, speaking, responding, music))
            assertEquals(WaveAction.ALARM, VoiceEventPolicy.wave(true, true, speaking, responding, music))
        }
    }

    @Test
    fun idleGestureRequiresSilenceAndNoTurn() {
        assertEquals(WaveAction.IDLE, VoiceEventPolicy.wave(true, false, false, false, false))
        assertEquals(WaveAction.MUSIC, VoiceEventPolicy.wave(true, false, false, false, true))
        assertEquals(WaveAction.BUSY, VoiceEventPolicy.wave(true, false, false, true, false))
        assertEquals(WaveAction.BUSY, VoiceEventPolicy.wave(true, false, true, false, false))
    }

    @Test
    fun onlyStopsAudibleRepliesInAnActiveTurn() {
        assertEquals(WaveAction.REPLY, VoiceEventPolicy.wave(true, false, true, true, false))
        assertEquals(WaveAction.REPLY, VoiceEventPolicy.wave(true, false, true, true, true))
    }

    @Test
    fun onlyLiveKitThresholdChangesSkipTheRestart() {
        assertFalse(VoiceEventPolicy.restartForWakeSetting("wakeWordThreshold", "livekit"))
        for (engine in listOf("openwakeword", "openwakeword_rt", "microwakeword")) {
            assertTrue(VoiceEventPolicy.restartForWakeSetting("wakeWordThreshold", engine))
        }
        for (setting in listOf("wakeWord", "wakeWordSound", "wakeWordEngine")) {
            assertTrue(VoiceEventPolicy.restartForWakeSetting(setting, "livekit"))
        }
    }
}
