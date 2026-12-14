package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.audio.DetectionBuffer
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import com.msp1974.vacompanion.audio.VACAAudioFormat
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The follow-up window: after a reply has played, the device listens for a few seconds without the
 * wake word. Nothing goes to Home Assistant unless someone starts speaking: until then the audio
 * stays here, with only the last [preRollMs] kept, and [detector] listens for speech.
 *
 * Once speech starts, [frames] gives the kept audio (so the first word isn't clipped) and then the
 * live audio, in order, for the follow-up request's pipeline. With no speech in time, [cancel]
 * drops it all.
 *
 * It listens as soon as it is created. Meant for a single reader of [frames].
 */
class FollowUpWindow(
    audio: Flow<ShortArray>,
    scope: CoroutineScope,
    private val detector: SpeechOnsetDetector = SpeechOnsetDetector(),
    preRollMs: Int = DEFAULT_PRE_ROLL_MS,
    sampleRate: Int = VACAAudioFormat.SAMPLE_RATE_HZ,
    capacityFrames: Int = DetectionBuffer.DEFAULT_CAPACITY_FRAMES,
) {
    private val preRollSamples = preRollMs * sampleRate / 1000
    private val preRoll = ArrayDeque<ShortArray>()
    private var keptSamples = 0
    private val channel = Channel<ShortArray>(capacityFrames, BufferOverflow.DROP_OLDEST)
    private val speech = CompletableDeferred<Boolean>()
    @Volatile private var cancelled = false

    private val job: Job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
        try {
            audio.collect { onFrame(it) }
        } finally {
            speech.complete(false)
            channel.close()
        }
    }

    // Called only from the collector above, one frame at a time.
    private fun onFrame(frame: ShortArray) {
        if (speech.isCompleted) {
            channel.trySend(frame)
            return
        }
        preRoll.addLast(frame)
        keptSamples += frame.size
        while (preRoll.size > 1 && keptSamples - preRoll.first().size >= preRollSamples) {
            keptSamples -= preRoll.removeFirst().size
        }
        if (detector.onFrame(frame)) {
            preRoll.forEach { channel.trySend(it) }
            preRoll.clear()
            keptSamples = 0
            speech.complete(true)
        }
    }

    /** Give an onset already in progress one short chance to finish qualifying. */
    suspend fun awaitSpeech(timeoutMs: Long): Boolean {
        val result = withTimeoutOrNull(timeoutMs) { speech.await() }
        if (result != null) return result && !cancelled
        if (timeoutMs <= 0 || cancelled || !detector.pendingSpeech) return false
        return withTimeoutOrNull(240L) { speech.await() } == true && !cancelled
    }

    /** The audio from just before speech started, then live audio, until [cancel]. */
    val frames: Flow<ShortArray> = channel.receiveAsFlow()

    val isCancelled: Boolean
        get() = cancelled

    /** Stops listening and drops anything not yet read. A reader's flow then ends. */
    fun cancel() {
        cancelled = true
        job.cancel()
        channel.close()
        while (channel.tryReceive().isSuccess) { /* dropped */ }
    }

    companion object {
        /** Audio kept from before speech was detected, so the start of the first word is sent. */
        const val DEFAULT_PRE_ROLL_MS = 500
    }
}
