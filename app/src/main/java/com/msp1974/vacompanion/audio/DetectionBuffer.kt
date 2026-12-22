package com.msp1974.vacompanion.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.launch

/**
 * Keeps the microphone audio from the moment a wake word is heard, while the devices that heard
 * it agree which one answers. Whatever was said in the meantime - the start of the command - is
 * then not lost: the winner reads [frames] to get the kept audio first and the live audio after
 * it, in order, with nothing missed or repeated at the join. The others [cancel].
 *
 * It listens as soon as it is created, so create it the instant the wake word is detected. If
 * nobody reads it, the oldest audio is dropped once [capacityFrames] is full.
 */
class DetectionBuffer private constructor(capacityFrames: Int) {
    private val channel = Channel<ShortArray>(capacityFrames, BufferOverflow.DROP_OLDEST)
    private var job: Job? = null
    private var detach: (() -> Unit)? = null
    @Volatile private var cancelled = false

    /** Listens to [audio] from now on. */
    constructor(
        audio: Flow<ShortArray>,
        scope: CoroutineScope,
        capacityFrames: Int = DEFAULT_CAPACITY_FRAMES,
    ) : this(capacityFrames) {
        // Started undispatched so the microphone is already being listened to when the constructor
        // returns; a frame arriving in between would be lost to everything that listens later.
        job = scope.launch(start = CoroutineStart.UNDISPATCHED) {
            try {
                audio.collect { channel.trySend(it) }
            } finally {
                channel.close()
            }
        }
    }

    /**
     * Starts with the audio [preRoll] kept from before the wake word was detected, which holds the
     * wake word itself, then carries on with live audio. [preRollMs] says how long that part is.
     */
    constructor(
        preRoll: PreRollRing,
        capacityFrames: Int = DEFAULT_CAPACITY_FRAMES + PRE_ROLL_FRAMES,
        trimQuiet: Boolean = false,
    ) : this(capacityFrames) {
        val (samples, stop) = preRoll.tap(channel, trimQuiet = trimQuiet)
        preRollMs = samples * 1000 / VACAAudioFormat.SAMPLE_RATE_HZ
        detach = stop
    }

    /** How much audio from before the detection [frames] starts with, in milliseconds. */
    var preRollMs: Int = 0
        private set

    internal var callerWake: CallerWake? = null
        private set

    /** The kept audio, then live audio, until [cancel]. Meant for a single reader. */
    val frames: Flow<ShortArray> = channel.receiveAsFlow()

    val isCancelled: Boolean
        get() = cancelled || job?.isActive == false

    /** Stops listening and drops whatever has not been read. The reader's flow then ends. */
    fun cancel() {
        cancelled = true
        callerWake?.invalidate()
        job?.cancel()
        detach?.invoke()
        // Closing ends a reader's flow, but it could still read what was kept first; empty the
        // channel so a device that lost can't pass on audio it was never meant to send.
        channel.close()
        while (channel.tryReceive().isSuccess) { /* dropped */ }
    }

    companion object {
        /**
         * On the fast path cover the handoff delay plus one 80 ms inference frame.
         * Only available when the user has enabled pre-roll. This is command audio,
         * not the two-second wake segment that requests server verification.
         */
        fun command(ring: PreRollRing, delayMs: Long, observeCaller: Boolean = false): DetectionBuffer {
            val buffer = DetectionBuffer(DEFAULT_CAPACITY_FRAMES)
            val tail = (80 + delayMs.coerceIn(0L, 160L)).toInt()
            // A capped tail shorter than the measured delay cannot bound the wake.
            if (observeCaller && delayMs in 0L..tail.toLong()) buffer.callerWake = CallerWake()
            val (_, stop) = ring.tap(buffer.channel, tail * VACAAudioFormat.SAMPLE_RATE_HZ / 1000,
                callerWake = buffer.callerWake)
            buffer.detach = stop
            return buffer
        }

        /** About 16 s of 80 ms frames: far longer than the decision takes. */
        const val DEFAULT_CAPACITY_FRAMES = 200

        /** Room for the pre-roll on top, in the smallest frames the microphone reads. */
        const val PRE_ROLL_FRAMES = 100
    }
}
