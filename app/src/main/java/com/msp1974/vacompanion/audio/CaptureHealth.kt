package com.msp1974.vacompanion.audio

// Aggregate evidence only. No audio, identities or references to Android objects.
internal class CaptureHealth(private val opened: Long) {
    private var reads = 0L
    private var short = 0L
    private var zero = 0L
    private var empty = 0L
    private var errors = 0L
    private var dead = 0L
    private var routed = 0L
    private var delivered = 0L
    private var lastRead: Long? = null
    private var lastOffer: Long? = null

    @Synchronized
    fun read(now: Long, n: Int, requested: Int, silent: Boolean, stale: Boolean, lost: Boolean) {
        when {
            stale -> routed++
            n < 0 -> { errors++; if (lost) dead++ }
            n == 0 -> empty++
            else -> {
                reads++
                if (n < requested) short++
                if (silent) zero++
                lastRead = now
            }
        }
    }

    @Synchronized
    fun offered(now: Long) {
        delivered++
        lastOffer = now
    }

    @Synchronized
    fun summary(now: Long, policy: Boolean?, muted: Boolean): String {
        fun age(at: Long?) = at?.let { (now - it).coerceAtLeast(0) } ?: -1L
        val blocked = when (policy) { null -> -1; true -> 1; false -> 0 }
        return "v1 upMs=${age(opened)} policy=$blocked muted=${if (muted) 1 else 0} " +
            "reads=$reads partial=$short zero=$zero empty=$empty errors=$errors dead=$dead " +
            "stale=$routed readAgeMs=${age(lastRead)} offered=$delivered offerAgeMs=${age(lastOffer)}"
    }
}

// Shared by subscriptions. A new subscriber, a single good read or a mute cycle
// cannot buy another burst of automatic repairs. Never treat ordinary silence as failure.
internal class RecorderBudget {
    private val recent = ArrayDeque<Long>()
    private var earliest = 0L
    private var blockedUntil = 0L
    private var pending = false

    private fun expire(now: Long) {
        while (recent.isNotEmpty() && now - recent.first() >= 60_000L) recent.removeFirst()
    }

    @Synchronized
    fun lost(now: Long) {
        pending = true
        earliest = now + 1_000L
        expire(now)
        if (recent.size >= 3) blockedUntil = now + 60_000L
    }

    // Charge the actual retry. Mute or an absent subscriber may have delayed
    // it by minutes. The first open after a long pause still counts.
    @Synchronized
    fun opening(now: Long) {
        if (!pending) return
        expire(now)
        check(waitMs(now) == 0L && recent.size < 3)
        recent.addLast(now)
        pending = false
    }

    // The deadline belongs to the recorder owner, not to a particular subscriber.
    @Synchronized
    fun waitMs(now: Long): Long = (maxOf(earliest, blockedUntil) - now).coerceAtLeast(0)

    @Synchronized
    fun blocked(now: Long) = now < blockedUntil
}
