package com.msp1974.vacompanion.wakeword.livekit

import java.util.concurrent.atomic.AtomicReference

/** Per-subscription counters. Times use elapsedRealtime, with -1 for absent samples.
 * No Android, I/O or audio references on the producer path. */
internal object JarvisSecondaryStatus {
    data class Snapshot(
        val session: Long,
        val observedAt: Long,
        val state: String,
        val submitted: Long = 0,
        val inferred: Long = 0,
        val slow: Long = 0,
        val cooldowns: Long = 0,
        val exits: Long = 0,
        val reason: String? = null,
        val suppressed: Long = 0,
        val lastInferenceAt: Long = -1,
        val retryAt: Long = -1,
        val lastSlowAt: Long = -1,
        val recentMaxMs: Long = -1,
        val freshness: String = "no_input",
    )

    private val latest = AtomicReference<Snapshot?>(null)

    fun begin(now: Long): Long {
        while (true) {
            val old = latest.get()
            val next = Snapshot((old?.session ?: 0L) + 1, now, "starting")
            if (latest.compareAndSet(old, next)) return next.session
        }
    }

    fun publish(
        session: Long, observedAt: Long, state: String, submitted: Long, inferred: Long,
        slow: Long, cooldowns: Long, exits: Long, reason: String?, suppressed: Long,
        lastInferenceAt: Long, retryAt: Long, lastSlowAt: Long, recentMaxMs: Long,
    ) {
        val terminal = when (state) {
            "closed", "cancelled", "failed" -> true
            "starting", "active", "cooldown" -> false
            else -> return
        }
        val safeReason = when (reason) {
            "closed", "cancelled", "failed", "overload" -> reason
            else -> null
        }
        val next = Snapshot(session, observedAt, state, submitted, inferred, slow, cooldowns,
            exits, safeReason, suppressed, lastInferenceAt, retryAt, lastSlowAt, recentMaxMs,
            if (terminal) "terminal" else if (submitted == 0L) "no_input" else "fresh")
        while (true) {
            val old = latest.get() ?: return
            if (session != old.session || old.freshness == "terminal") return
            if (!terminal && observedAt < old.observedAt) return
            if (latest.compareAndSet(old, next)) return
        }
    }

    fun snapshot(now: Long): Snapshot? {
        val value = latest.get() ?: return null
        // Allow two missed 15 s producer reports. A stale sample is never proof of activity.
        return if (value.freshness == "fresh" && now - value.observedAt !in 0L..30_000L)
            value.copy(freshness = "stale") else value
    }

    /** Owned by one Wyoming connection's pinger. A reconnect gets the current sample.
     * Silence can yield one stale transition, never a stream of duplicate samples. */
    class Reporter {
        private var lastSent: Snapshot? = null
        private var sentAt = -1L

        fun poll(now: Long): Snapshot? {
            if (sentAt >= 0 && now - sentAt < 30_000L) return null
            val next = snapshot(now) ?: return null
            if (next == lastSent) return null
            lastSent = next
            sentAt = now
            return next
        }
    }
}
