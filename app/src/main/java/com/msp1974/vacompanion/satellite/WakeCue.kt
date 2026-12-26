package com.msp1974.vacompanion.satellite

import java.util.concurrent.atomic.AtomicBoolean

internal enum class WakeCue {
    IMMEDIATE, WON, READY;

    companion object {
        // Use the buffer actually sent. Commands and manual wakes have no wake segment.
        fun plan(spoken: Boolean, wakeMs: Int, onlyWinner: Boolean): WakeCue = when {
            spoken && wakeMs > 0 -> READY
            onlyWinner -> WON
            else -> IMMEDIATE
        }
    }
}

/** Per pipeline. A queued callback has no authority over another request. */
internal class ReadyCue(private val generation: Long) {
    private val pending = AtomicBoolean(true)

    fun take(current: Long, owner: Boolean, connected: Boolean, muted: Boolean, listening: Boolean) =
        pending.compareAndSet(true, false) && current == generation && owner &&
            connected && !muted && listening
}
