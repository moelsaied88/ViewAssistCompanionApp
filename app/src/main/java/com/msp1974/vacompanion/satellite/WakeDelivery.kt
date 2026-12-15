package com.msp1974.vacompanion.satellite

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow

/** One reader for the winning device's existing DetectionBuffer. The HA Voice Support
 * 0.3.1 verifier may request up to 300 ms beyond the detection (wake_kaldi.TAIL_MS)
 * to check a clipped word. This is part of the same stream, and must NOT change
 * the advertised detection boundary. A refusal cancels the reader at the gate. */
internal class WakeDelivery(wakeMs: Int, rate: Int) {
    private val command = CompletableDeferred<Unit>()
    private val prefixSamples = if (wakeMs > 0) (wakeMs + 300L) * rate / 1000 else 0L

    fun transcribe() { command.complete(Unit) }

    suspend fun forward(frames: Flow<ShortArray>, send: (ShortArray) -> Unit) {
        var left = prefixSamples
        frames.collect { frame ->
            if (left <= 0) {
                command.await()
                send(frame)
            } else if (left >= frame.size) {
                send(frame)
                left -= frame.size
            } else {
                send(frame.copyOfRange(0, left.toInt()))
                command.await()
                send(frame.copyOfRange(left.toInt(), frame.size))
                left = 0
            }
        }
    }
}

// Long speech must not consume the entire reply budget. Extra time applies only
// after the microphone has unsubscribed, with a hard ceiling on a stalled request.
internal fun replyGrace(elapsedMs: Long, waitingForReply: Boolean, sinceTranscriptMs: Long) =
    waitingForReply && elapsedMs < 40_000 && sinceTranscriptMs < 20_000
