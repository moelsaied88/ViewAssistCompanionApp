package com.msp1974.vacompanion.audio

import java.lang.ref.WeakReference
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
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
    // Absolute sample index of the oldest retained sample. Never rewind across mute/stop.
    private var oldest = 0L
    private val frames = ArrayDeque<ShortArray>()
    private var samples = 0
    private val taps = mutableListOf<SendChannel<ShortArray>>()
    private val muted = MutableStateFlow(false)
    private var job: Job? = null

    @OptIn(ExperimentalCoroutinesApi::class)
    @Synchronized
    fun start() {
        if (job?.isActive == true) return
        // stop() clears what was kept; the shared microphone flow never ends on its own.
        job = scope.launch {
            muted.flatMapLatest { if (it) emptyFlow() else audio }.collect { add(it) }
        }
    }

    @Synchronized
    fun stop() {
        job?.cancel()
        job = null
        clear()
    }

    fun setMuted(value: Boolean) {
        muted.value = value
        // Nothing heard before a mute is kept for after it.
        if (value) synchronized(lock) {
            oldest += samples
            frames.clear()
            samples = 0
        }
    }

    val isRunning: Boolean
        get() = job?.isActive == true

    private fun add(frame: ShortArray) = synchronized(lock) {
        if (muted.value) return@synchronized
        frames.addLast(frame)
        samples += frame.size
        while (samples - frames.first().size >= capacitySamples) {
            val removed = frames.removeFirst().size
            oldest += removed
            samples -= removed
        }
        taps.forEach { it.trySend(frame) }
    }

    private fun clear() = synchronized(lock) {
        oldest += samples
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
            trimQuiet: Boolean = false, callerWake: CallerWake? = null): Pair<Int, () -> Unit> = synchronized(lock) {
        val drop = if (trimQuiet && !muted.value) QuietLead.drop(frames, samples) else 0
        val count = minOf(samples - drop, limit.coerceAtLeast(0))
        var skip = samples - count
        var mark = callerWake
        for (frame in frames) {
            if (skip >= frame.size) {
                skip -= frame.size
            } else {
                val sent = if (skip == 0) frame else frame.copyOfRange(skip, frame.size)
                channel.trySend(sent)
                if (mark != null) {
                    if (count == limit && samples - count >= CALLER_SAMPLES && !muted.value) {
                        mark.anchor(this, oldest + samples - count, sent)
                    }
                    mark = null
                }
                skip = 0
            }
        }
        taps.add(channel)
        count to { synchronized(lock) { taps.remove(channel) }; Unit }
    }

    // Use the exact start of the command tap, never the current end of the ring.
    internal fun before(position: Long, first: ShortArray): ShortArray? = synchronized(lock) {
        val available = position - oldest
        if (muted.value || available !in CALLER_SAMPLES.toLong()..samples.toLong()) return null
        if (frames.count { it === first } > 1) return null
        val wake = ShortArray(CALLER_SAMPLES)
        var skip = available.toInt() - wake.size
        var copied = 0
        for (frame in frames) {
            if (skip >= frame.size) {
                skip -= frame.size
                continue
            }
            val n = minOf(wake.size - copied, frame.size - skip)
            frame.copyInto(wake, copied, skip, skip + n)
            copied += n
            if (copied == wake.size) return wake
            skip = 0
        }
        wake.fill(0)
        null
    }

    companion object {
        /** Long enough for any wake word, with a little before it. */
        const val DEFAULT_CAPACITY_MS = 2000
    }
}

private const val CALLER_SAMPLES = 12800 // 800 ms at 16 kHz

/** Metadata only. Never keep a frame alive or add a microphone subscriber. */
class CallerWake internal constructor() {
    private val read = AtomicReference<((ShortArray) -> ShortArray?)?>()

    internal fun anchor(ring: PreRollRing, position: Long, sent: ShortArray) {
        val first = WeakReference(sent)
        val source = WeakReference(ring)
        read.set { forwarded ->
            if (first.get() !== forwarded) null
            else source.get()?.before(position, forwarded)
        }
    }

    internal fun invalidate() = read.set(null)

    internal fun take(first: ShortArray): ShortArray? = read.getAndSet(null)?.invoke(first)
}
