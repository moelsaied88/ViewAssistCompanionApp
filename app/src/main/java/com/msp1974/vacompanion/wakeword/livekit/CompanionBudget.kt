package com.msp1974.vacompanion.wakeword.livekit

/** Back off only the optional inference worker. LiveKit never blocks.
 * Budget and retry state belong to a single unmuted engine subscription.
 */
internal class CompanionBudget {
    enum class Step { CONTINUE, COOL_DOWN, FALL_BACK }
    private var debt = 0
    private var pauses = 0
    private var healthy = 0
    private var resumeAt = 0L

    fun accepts(capturedAt: Long) = capturedAt >= resumeAt

    fun observe(finishedAt: Long, elapsedMs: Long): Step {
        if (elapsedMs > 35L) {
            debt++
            healthy = 0
        } else {
            debt = maxOf(0, debt - 1)
            if (++healthy >= 750) { // one minute of fast, 80 ms frames
                pauses = 0
                healthy = 0
            }
        }
        if (debt < 5) return Step.CONTINUE
        debt = 0
        if (pauses >= 2) return Step.FALL_BACK
        resumeAt = finishedAt + if (pauses++ == 0) 2_000L else 8_000L
        return Step.COOL_DOWN
    }
}
