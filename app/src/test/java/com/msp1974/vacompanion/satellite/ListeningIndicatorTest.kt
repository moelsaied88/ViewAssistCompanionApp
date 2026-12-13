package com.msp1974.vacompanion.satellite

import org.junit.Assert.assertEquals
import org.junit.Test

class ListeningIndicatorTest {

    private val changes = mutableListOf<Boolean>()
    private val indicator = ListeningIndicator { changes.add(it) }

    @Test
    fun listeningTurnsOnAndOffWithItsPipeline() {
        indicator.update(1, true)
        indicator.update(1, true) // VOICE_STARTED after LISTENING
        indicator.update(1, false)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun stagesBeforeListeningChangeNothing() {
        indicator.update(1, false)
        assertEquals(emptyList<Boolean>(), changes)
    }

    @Test
    fun theEndOfAnOldPipelineDoesNotHideAFollowUp() {
        indicator.update(1, true)
        indicator.update(1, false)
        indicator.update(2, true) // follow-up question starts listening
        indicator.update(1, false) // late report from the reply's pipeline
        assertEquals(listOf(true, false, true), changes)
        indicator.update(2, false)
        assertEquals(listOf(true, false, true, false), changes)
    }

    @Test
    fun aNewPipelineTakesOverWithoutFlicker() {
        indicator.update(1, true)
        indicator.update(2, true)
        indicator.update(1, false)
        assertEquals(listOf(true), changes)
        indicator.update(2, false)
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun clearTurnsListeningOffOnce() {
        indicator.clear()
        indicator.update(1, true)
        indicator.clear()
        indicator.clear()
        assertEquals(listOf(true, false), changes)
    }

    @Test
    fun aWakeWordShowsTheGlowBeforeHomeAssistantSaysListen() {
        val wake = PipelineStartMode.WAKE_WORD_DETECTED
        assertEquals(true, ListeningIndicator.showsListening(PipelineStage.STARTED, wake))
        assertEquals(true, ListeningIndicator.showsListening(PipelineStage.LISTENING, wake))
        assertEquals(false, ListeningIndicator.showsListening(PipelineStage.VOICE_STOPPED, wake))
        assertEquals(false, ListeningIndicator.showsListening(PipelineStage.ENDED, wake))
    }

    @Test
    fun otherPipelinesShowTheGlowOnlyWhileHomeAssistantListens() {
        val followUp = PipelineStartMode.CONTINUE_CONVERSATION
        assertEquals(false, ListeningIndicator.showsListening(PipelineStage.STARTED, followUp))
        assertEquals(true, ListeningIndicator.showsListening(PipelineStage.LISTENING, followUp))
        assertEquals(false, ListeningIndicator.showsListening(PipelineStage.STARTED, PipelineStartMode.START_STREAM_TTS))
    }
}
