package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Test

class SatelliteAudioPipelineStopTest {

    @Test
    fun onlyAStopDuringTheReplyOwesHomeAssistantPlayed() {
        val pending = PipelineStage.entries.filter { SatelliteAudioPipeline.isReplyPending(it) }
        assertEquals(
            listOf(PipelineStage.AWAITING_TTS, PipelineStage.STARTING_TTS, PipelineStage.STREAMING_TTS),
            pending,
        )
    }
}
