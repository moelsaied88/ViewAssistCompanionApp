package com.msp1974.vacompanion.audio

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch

/**
 * Keeps the last few seconds of microphone audio while wake word detection runs, so that the
 * wake word itself can be sent to Home Assistant at the start of the pipeline's audio. Home
 * Assistant can then check the wake word for itself (and leaves it out of the transcript).
 *
 * It listens only while it is started and not muted, the same as the wake word engine, so it
 * never opens the microphone when the engine would not.
 *
 * At a detection, [tap] hands what was kept to a reader and then passes it every new frame, with
 * nothing missed or repeated at the join, because both happen under the same lock as the
 * frames being added.
 */
class PreRollRing(
    private val audio: Flow<ShortArray>,
    private val scope: CoroutineScope,
    private val capacitySamples: Int = DEFAULT_CAPACITY_MS * VACAAudioFormat.SAMPLE_RATE_HZ / 1000,
) {
    private val lock = Any()
    private val frames = ArrayDeque<ShortArray>()
    private var samples = 0
    private val taps = mutableListOf<SendChannel<ShortArray>>()
    private val muted = MutableStateFlow(false)
    private var job: Job? = null
    private var source: MicrophoneAudioStream? = null
    private var epoch = 0L
    private var revision = 0L

    internal constructor(microphone: MicrophoneAudioStream, scope: CoroutineScope) :
        this(microphone.audio, scope) {
        source = microphone
        epoch = microphone.generation
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        // stop() clears what was kept; the shared microphone flow never ends on its own.
        val owner = synchronized(lock) { ++revision }
        job = scope.launch {
            muted.collectLatest { isMuted ->
                if (isMuted) return@collectLatest
                val mic = source
                if (mic == null) audio.collect { add(owner, 0L, it) }
                else mic.preRollAudio.collect { add(owner, it.epoch, it.samples) }
            }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        synchronized(lock) { revision++; clear() }
    }

    fun setMuted(value: Boolean) {
        muted.value = value
        // Nothing heard before a mute is kept for after it.
        if (value) synchronized(lock) { frames.clear(); samples = 0 }
    }

    val isRunning: Boolean
        get() = job?.isActive == true

    private fun discardStale() {
        val now = source?.generation ?: return
        if (epoch != now) {
            // Channel.close alone leaves queued pre-loss audio readable.
            taps.forEach { if (it is kotlinx.coroutines.channels.Channel<*>) it.cancel() }
            clear()
            epoch = now
        }
    }

    private fun add(owner: Long, origin: Long, frame: ShortArray?) = synchronized(lock) {
        if (owner != revision) return@synchronized
        discardStale()
        if (muted.value || origin != epoch || frame == null || frame.isEmpty()) return@synchronized
        frames.addLast(frame)
        samples += frame.size
        while (samples - frames.first().size >= capacitySamples) {
            samples -= frames.removeFirst().size
        }
        taps.forEach { it.trySend(frame) }
    }

    private fun clear() = synchronized(lock) {
        frames.clear()
        samples = 0
        taps.forEach { it.close() }
        taps.clear()
    }

    /**
     * Sends what was kept into [channel], then every new frame until the returned function is
     * called. Returns how many samples were kept, so the reader knows how long the pre-roll is.
     */
    fun tap(channel: SendChannel<ShortArray>, limit: Int = Int.MAX_VALUE,
            trimQuiet: Boolean = false): Pair<Int, () -> Unit> = synchronized(lock) {
        // A tap can race the marker, or the marker can be evicted from a full queue.
        discardStale()
        val drop = if (trimQuiet && !muted.value) QuietLead.drop(frames, samples) else 0
        val count = minOf(samples - drop, limit.coerceAtLeast(0))
        var skip = samples - count
        for (frame in frames) {
            if (skip >= frame.size) {
                skip -= frame.size
            } else {
                channel.trySend(if (skip == 0) frame else frame.copyOfRange(skip, frame.size))
                skip = 0
            }
        }
        taps.add(channel)
        count to { synchronized(lock) { taps.remove(channel) }; Unit }
    }

    companion object {
        /** Long enough for any wake word, with a little before it. */
        const val DEFAULT_CAPACITY_MS = 2000
    }
}
