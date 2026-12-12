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
}
