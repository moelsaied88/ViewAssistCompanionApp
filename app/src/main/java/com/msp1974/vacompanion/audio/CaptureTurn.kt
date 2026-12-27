package com.msp1974.vacompanion.audio

/** Serialize a turn's outgoing packets with recorder failure, including a packet
 * suspended at the wake verifier. The loss callback also works with no next frame. */
internal class CaptureTurn(
    private val generation: Long,
    private val currentGeneration: () -> Long,
    private val ownsTurn: () -> Boolean,
    private val listening: () -> Boolean,
    private val abort: (remoteStarted: Boolean) -> Unit,
    private var remoteStarted: Boolean,
) {
    @Volatile var aborted = false
        private set

    @Synchronized
    fun lost(next: Long) {
        if (aborted || generation >= next || !ownsTurn() || !listening()) return
        aborted = true
        abort(remoteStarted)
    }

    @Synchronized
    fun send(startsRun: Boolean, capturePacket: Boolean, write: () -> Unit) {
        if (aborted || !ownsTurn()) return
        val now = currentGeneration()
        if (now != generation) {
            lost(now)
            // Preserve acknowledgments for a reply already being played.
            if (aborted || capturePacket || startsRun) return
        }
        if (startsRun) remoteStarted = true
        write()
    }
}
