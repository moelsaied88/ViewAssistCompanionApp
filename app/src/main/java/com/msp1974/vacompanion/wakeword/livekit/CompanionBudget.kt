package com.msp1974.vacompanion.wakeword.livekit

/** Back off only the optional inference worker. LiveKit never blocks.
 * Budget and retry state belong to a single unmuted engine subscription.
 */
internal class CompanionBudget {
    enum class Step { CONTINUE, COOL_DOWN }
    private var debt = 0
    private val pauses = ArrayDeque<Long>(2)
    private var healthy = 0
    private var nextLongPauseAt = 0L
    var resumeAt = 0L
        private set

    fun accepts(capturedAt: Long) = capturedAt >= resumeAt

    fun observe(finishedAt: Long, elapsedMs: Long): Step {
        if (elapsedMs > 35L) {
            debt++
            healthy = 0
        } else {
            debt = maxOf(0, debt - 1)
            if (++healthy >= 750) { // Reset escalation but preserve the long-pause limit.
                pauses.clear()
                healthy = 0
            }
        }
        if (debt < 5) return Step.CONTINUE
        debt = 0

        // Only the latest two pause starts inside the rolling ten minutes matter.
        while (pauses.isNotEmpty() && finishedAt - pauses.first() >= 600_000L) {
            pauses.removeFirst()
        }
        resumeAt = when (pauses.size) {
            0 -> finishedAt + 2_000L
            1 -> finishedAt + 8_000L
            else -> {
                pauses.removeFirst()
                if (finishedAt < nextLongPauseAt) {
                    // Wait for the cap to expire, with at least eight seconds of rest.
                    maxOf(nextLongPauseAt, finishedAt + 8_000L)
                } else {
                    nextLongPauseAt = finishedAt + 1_800_000L
                    finishedAt + 300_000L
                }
            }
        }
        pauses.addLast(finishedAt)
        return Step.COOL_DOWN
    }
}
