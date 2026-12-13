package com.msp1974.vacompanion.satellite

/**
 * Whether this device is listening to the user, across audio pipelines, for the on-screen
 * listening glow. A pipeline that is being replaced can report its end after the next one has
 * started listening (a follow-up question starts as the reply's pipeline is torn down), so only
 * the pipeline that turned listening on can turn it off again. [onChange] is called only when the
 * answer changes.
 */
class ListeningIndicator(private val onChange: (Boolean) -> Unit) {
    private var owner: Long? = null

    @Synchronized
    fun update(pipelineId: Long, listening: Boolean) {
        if (listening) {
            val wasListening = owner != null
            owner = pipelineId
            if (!wasListening) onChange(true)
        } else if (owner == pipelineId) {
            owner = null
            onChange(false)
        }
    }

    /** Turns listening off whichever pipeline turned it on, as when the satellite stops. */
    @Synchronized
    fun clear() {
        if (owner != null) {
            owner = null
            onChange(false)
        }
    }

    companion object {
        /**
         * Whether a pipeline at [stage], started by [startMode], shows the listening glow. After
         * the wake word it shows at once, like a Nest speaker, while Home Assistant checks the
         * wake word again: the speech is kept meanwhile, and a "no" from that check ends the
         * pipeline, which turns the glow off. Otherwise only while Home Assistant is listening.
         */
        fun showsListening(stage: PipelineStage, startMode: PipelineStartMode): Boolean = when (stage) {
            PipelineStage.LISTENING, PipelineStage.VOICE_STARTED -> true
            PipelineStage.STARTING, PipelineStage.STARTED -> startMode == PipelineStartMode.WAKE_WORD_DETECTED
            else -> false
        }
    }
}
