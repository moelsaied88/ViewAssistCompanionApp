package com.msp1974.vacompanion.audio

import timber.log.Timber
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * The echo reference for WebRTC's echo canceller (AEC3): what this app's own players are sending
 * to the speaker, as 16 kHz mono 10 ms frames, so the microphone path can take it back out of what
 * it hears. This is what lets the wake word through while the device itself is playing.
 *
 * Players push the PCM they hand their AudioTrack ([Source.push]), in any rate and channel count.
 * It is mixed down to mono, brought to 16 kHz and placed in 10 ms slots on a shared timeline
 * (slot = monotonic time / 10 ms). A source's frames go into consecutive slots from the moment it
 * started: players write ahead into their AudioTrack at the rate it plays, so a frame's slot is
 * close to when it is actually heard. A source that falls behind (an underrun, a pause, a new
 * stream) restarts at the current slot; one that runs too far ahead is held at [MAX_LEAD_FRAMES].
 *
 * The microphone path reads it with a [Reader]: one reference frame for every 10 ms capture frame,
 * the sum of every source's frame for that slot, or silence when nothing is playing. A reference
 * frame is always handed over before its echo can reach the microphone (by the output plus input
 * latency, typically under 200 ms), which AEC3's own delay estimator then measures.
 *
 * Logcat keyword: `EchoRef`.
 */
class EchoReference internal constructor(private val nanoClock: () -> Long) {

    enum class Encoding(val bytesPerSample: Int) { PCM_16(2), PCM_FLOAT(4) }

    private val sources = mutableListOf<Source>()

    // Reference samples that had to be clamped to the 16-bit range (a float source over full
    // scale, or sources summed over it), since the last stats line. A clipped reference is no
    // longer a linear copy of what was played, which hurts the echo canceller.
    private var clipped = 0L

    // Times a playing source's frames were moved to where its player said they would be heard,
    // since the last stats line.
    private var rescheduled = 0

    /** The source called [name], created on first use. Players keep the same name across tracks. */
    fun source(name: String): Source = synchronized(this) {
        sources.firstOrNull { it.name == name } ?: Source(name).also { sources.add(it) }
    }

    fun newReader(): Reader = Reader()

    private fun currentSlot(): Long = nanoClock() / FRAME_NANOS

    /** One player's audio, scheduled on the shared timeline. */
    inner class Source internal constructor(val name: String) {
        private val slots = Array(RING_FRAMES) { ShortArray(FRAME_SAMPLES) }
        private val tags = LongArray(RING_FRAMES) { NO_SLOT }
        private var nextSlot = NO_SLOT

        // Resampler state: the input format, and the part-built output sample.
        private var inRate = 0
        private var inChannels = 0
        private var step = 1.0
        private var fill = 0.0
        private var acc = 0.0

        // The part-built output frame.
        private val frame = ShortArray(FRAME_SAMPLES)
        private var frameFill = 0

        /**
         * Adds the interleaved PCM between [pcm]'s position and limit, about to be played at
         * [gain] (the player's software volume, 0..1). Call it just before the audio goes into the
         * AudioTrack. [pcm]'s position is left as it is.
         *
         * [aheadNanos], when the player knows it, is how long from now until the first of these
         * samples is heard (from the AudioTrack's timestamp and what is queued ahead of them).
         * The frames are then placed at that moment on the timeline, rather than just after the
         * source's previous ones: each player queues audio at its own distance ahead of the
         * speaker, so without it the delay to the echo differs between players.
         */
        fun push(
            pcm: ByteBuffer,
            sampleRate: Int,
            channels: Int,
            encoding: Encoding,
            gain: Float = 1f,
            aheadNanos: Long? = null,
        ) {
            if (sampleRate <= 0 || channels <= 0) return
            // A read-only duplicate is big-endian whatever the original was: PCM is little-endian.
            val buf = pcm.duplicate().order(ByteOrder.LITTLE_ENDIAN)
            val frameBytes = encoding.bytesPerSample * channels
            val frames = buf.remaining() / frameBytes
            if (frames == 0) return
            // Mixed down by averaging; float samples are scaled to the 16-bit range.
            val scale = gain.coerceIn(0f, 1f).toDouble() / channels *
                (if (encoding == Encoding.PCM_FLOAT) Short.MAX_VALUE.toDouble() else 1.0)
            synchronized(this@EchoReference) {
                if (sampleRate != inRate || channels != inChannels) {
                    if (inRate != 0) Timber.d("EchoRef: $name is now $sampleRate Hz x$channels")
                    inRate = sampleRate
                    inChannels = channels
                    step = sampleRate.toDouble() / SAMPLE_RATE
                    fill = 0.0
                    acc = 0.0
                }
                if (aheadNanos != null) schedule(aheadNanos)
                var pos = buf.position()
                repeat(frames) {
                    var sum = 0.0
                    for (c in 0 until channels) {
                        sum += if (encoding == Encoding.PCM_16) buf.getShort(pos).toDouble() else buf.getFloat(pos).toDouble()
                        pos += encoding.bytesPerSample
                    }
                    resample(sum * scale)
                }
            }
        }

        /**
         * Moves the frame being built to the slot in which the player says it will be heard, if
         * that is more than [SCHEDULE_TOLERANCE_FRAMES] from where it would otherwise go. Small
         * differences are left alone so the timeline stays continuous.
         */
        private fun schedule(aheadNanos: Long) {
            val ahead = aheadNanos.coerceIn(0L, MAX_LEAD_FRAMES * FRAME_NANOS)
            // The frame being built already holds [frameFill] samples from earlier pushes.
            val startNanos = nanoClock() + ahead - frameFill * FRAME_NANOS / FRAME_SAMPLES
            val target = Math.floorDiv(startNanos, FRAME_NANOS)
            if (nextSlot == NO_SLOT || Math.abs(nextSlot - target) > SCHEDULE_TOLERANCE_FRAMES) {
                val now = currentSlot()
                if (nextSlot == NO_SLOT || now - nextSlot > IDLE_FRAMES) {
                    Timber.d("EchoRef: $name started ($inRate Hz x$inChannels, heard in ${ahead / 1_000_000} ms)")
                } else if (nextSlot >= now) {
                    rescheduled++
                }
                nextSlot = target
            }
        }

        /** Drops everything scheduled, for when the player throws away what it had queued. */
        fun flush() {
            synchronized(this@EchoReference) {
                tags.fill(NO_SLOT)
                nextSlot = NO_SLOT
                frameFill = 0
                fill = 0.0
                acc = 0.0
            }
        }

        /**
         * Brings one input sample to 16 kHz: each output sample is the average of the input over
         * its 1/16000 s, which also filters out most of what would alias when downsampling.
         */
        private fun resample(x: Double) {
            var take = 1.0
            while (take > 0.0) {
                val room = step - fill
                if (take < room) {
                    acc += x * take
                    fill += take
                    take = 0.0
                } else {
                    acc += x * room
                    take -= room
                    emit(acc / step)
                    acc = 0.0
                    fill = 0.0
                }
            }
        }

        private fun emit(sample: Double) {
            val v = sample.roundToInt()
            if (v > Short.MAX_VALUE || v < Short.MIN_VALUE) clipped++
            frame[frameFill++] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            if (frameFill == FRAME_SAMPLES) {
                frameFill = 0
                commitFrame()
            }
        }

        private fun commitFrame() {
            val now = currentSlot()
            if (nextSlot < now) {
                if (nextSlot == NO_SLOT || now - nextSlot > IDLE_FRAMES) {
                    Timber.d("EchoRef: $name started ($inRate Hz x$inChannels)")
                }
                nextSlot = now
            } else if (nextSlot > now + MAX_LEAD_FRAMES) {
                nextSlot = now + MAX_LEAD_FRAMES
            }
            val i = Math.floorMod(nextSlot, RING_FRAMES)
            frame.copyInto(slots[i])
            tags[i] = nextSlot
            nextSlot++
        }

        /** Read a bounded, timestamped window of this player only. Missing slots
         * are silent. Never advance the main canceller's cursor or change its mix. */
        internal fun copyWindow(out: ShortArray, captureEndNanos: Long, leadFrames: Int) {
            require(out.size % FRAME_SAMPLES == 0)
            val last = Math.floorDiv(captureEndNanos - FRAME_NANOS / 2, FRAME_NANOS) + leadFrames
            val size = out.size / FRAME_SAMPLES
            synchronized(this@EchoReference) {
                for (f in 0 until size) {
                    val slot = last - size + 1 + f
                    val index = Math.floorMod(slot, RING_FRAMES)
                    val at = f * FRAME_SAMPLES
                    if (tags[index] == slot) slots[index].copyInto(out, at)
                    else out.fill(0, at, at + FRAME_SAMPLES)
                }
            }
        }

        /** Adds this source's frame for [slot], if it has one, to [mix]; true if it had one. */
        internal fun addTo(mix: IntArray, slot: Long): Boolean {
            val i = Math.floorMod(slot, RING_FRAMES)
            if (tags[i] != slot) return false
            val s = slots[i]
            for (n in 0 until FRAME_SAMPLES) mix[n] += s[n]
            return true
        }
    }

    /**
     * The microphone side: hands out one reference frame per capture frame, in step with the
     * capture stream. Reads don't consume anything, so several readers can share the reference.
     */
    inner class Reader internal constructor() {
        private var nextSlot = NO_SLOT
        private val mix = IntArray(FRAME_SAMPLES)

        // Stats for the periodic log line.
        private var windowStart = NO_SLOT
        private var fed = 0
        private var withAudio = 0
        private var resyncs = 0
        private val heard = linkedSetOf<String>()

        /**
         * Fills [out] with the reference frames for [frames] capture frames just read, oldest
         * first ([frames] x [FRAME_SAMPLES] samples). Returns how many had audio in them.
         */
        fun read(out: ShortArray, frames: Int): Int = synchronized(this@EchoReference) {
            // The capture frames just read cover the last [frames] slots. Keep one slot per frame;
            // jump to the clock only if that drifts too far behind, or at all ahead (a reference
            // newer than the capture would come after its echo).
            readFrom(out, frames, currentSlot(), aheadAllowed = 0)
        }

        /**
         * Like [read], for capture frames whose last sample was recorded at [captureEndNanos]
         * (on the [System.nanoTime] clock, as AudioRecord's timestamp gives it), and reading
         * [leadFrames] slots further on than that. The lead lets a later stage find the delay to
         * the echo even when it is a little shorter than the timestamps say.
         */
        fun read(out: ShortArray, frames: Int, captureEndNanos: Long, leadFrames: Int): Int =
            synchronized(this@EchoReference) {
                // The slot the middle of the last capture frame falls in.
                val last = Math.floorDiv(captureEndNanos - FRAME_NANOS / 2, FRAME_NANOS) + leadFrames
                readFrom(out, frames, last, aheadAllowed = CAPTURE_JITTER_FRAMES)
            }

        private fun readFrom(out: ShortArray, frames: Int, last: Long, aheadAllowed: Int): Int {
            val now = currentSlot()
            val first = last - frames + 1
            if (nextSlot == NO_SLOT || nextSlot > first + aheadAllowed || nextSlot < first - MAX_READER_LAG_FRAMES) {
                if (nextSlot != NO_SLOT) resyncs++
                nextSlot = first
            }
            if (windowStart == NO_SLOT) windowStart = now

            var audible = 0
            for (f in 0 until frames) {
                mix.fill(0)
                var any = false
                for (source in sources) {
                    if (source.addTo(mix, nextSlot)) {
                        any = true
                        heard.add(source.name)
                    }
                }
                val base = f * FRAME_SAMPLES
                for (n in 0 until FRAME_SAMPLES) {
                    val v = mix[n]
                    if (v > Short.MAX_VALUE || v < Short.MIN_VALUE) clipped++
                    out[base + n] = v.coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                if (any) audible++
                nextSlot++
            }

            fed += frames
            withAudio += audible
            if (now - windowStart >= STATS_FRAMES) {
                if (withAudio > 0) {
                    Timber.i(
                        "EchoRef: AEC fed $fed reference frames in ${(now - windowStart) / 100} s, " +
                            "$withAudio with audio, ${fed - withAudio} silence, $resyncs resyncs, " +
                            "$clipped samples clipped, $rescheduled sources rescheduled " +
                            "(sources: ${heard.joinToString()})"
                    )
                }
                windowStart = now
                clipped = 0
                rescheduled = 0
                fed = 0
                withAudio = 0
                resyncs = 0
                heard.clear()
            }
            return audible
        }
    }

    companion object {
        const val SAMPLE_RATE = 16_000

        /** 10 ms at 16 kHz, the frame WebRTC works on. */
        const val FRAME_SAMPLES = 160

        private const val FRAME_NANOS = 10_000_000L
        private const val NO_SLOT = Long.MIN_VALUE

        /** Frames kept per source (5.12 s): the furthest ahead a source may run, plus room behind. */
        private const val RING_FRAMES = 512

        /** The furthest ahead of now a source's frames are scheduled (4 s). */
        internal const val MAX_LEAD_FRAMES = 400

        /** A reader further behind the clock than this (200 ms) jumps forward. */
        internal const val MAX_READER_LAG_FRAMES = 20

        /** How far (50 ms) a source's frames may drift from where its player says they are heard. */
        internal const val SCHEDULE_TOLERANCE_FRAMES = 5

        /** How far (20 ms) ahead of a timestamped capture a reader may be before it resyncs. */
        internal const val CAPTURE_JITTER_FRAMES = 2

        /** A source idle this long (1 s) logs that it started again. */
        private const val IDLE_FRAMES = 100

        /** How often the reader logs its stats while a reference is playing (30 s). */
        private const val STATS_FRAMES = 3_000

        /** The one reference the players and the microphone share. */
        val shared = EchoReference { System.nanoTime() }
    }
}
