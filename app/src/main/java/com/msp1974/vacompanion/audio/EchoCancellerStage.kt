package com.msp1974.vacompanion.audio

import timber.log.Timber
import kotlin.concurrent.thread

/**
 * The echo cancellation in front of WebRTC's processing, for the "Echo canceller" setting
 * ([mode]): it reads the echo reference, lines it up with the echo ([EchoAligner]), runs the
 * neural echo canceller if the mode uses it, and hands WebRTC's echo canceller (AEC3) the
 * reference it should use ([aec3Reference]):
 *
 * - [EchoCancellerMode.WEBRTC]: the aligned reference.
 * - [EchoCancellerMode.NEURAL]: silence, so AEC3 does nothing, until the neural canceller can't
 *   run or gives up; then the aligned reference.
 * - [EchoCancellerMode.NEURAL_THEN_WEBRTC]: the aligned reference, 30 ms later while the neural
 *   canceller runs, as its output is.
 *
 * The neural canceller is loaded on a background thread ([neuralLoader]); until it is ready the
 * microphone passes straight through. If it can't be loaded, or fails or gives up later, that is
 * logged once and the stage carries on as [EchoCancellerMode.WEBRTC] would. Nothing in here may
 * throw into the microphone path.
 *
 * Every [STATS_FRAMES] (30 s) with something playing it logs one "EchoCanceller:" line.
 */
class EchoCancellerStage(
    val mode: EchoCancellerMode,
    private val reader: EchoReference.Reader,
    neuralLoader: (() -> NeuralEchoCanceller)? = null,
) : AutoCloseable {

    private val aligner = EchoAligner(LEAD_FRAMES * FRAME)

    private var refRaw = ShortArray(0)
    private var aligned = ShortArray(0)
    private var aec3Ref = ShortArray(0)
    private var audibleFrames = 0

    // The aligned reference, 30 ms late, for AEC3 behind the neural canceller.
    private val lateRing = ShortArray(LATE_RING)
    private var lateAt = 0L

    @Volatile
    private var loaded: NeuralEchoCanceller? = null
    private var neural: NeuralEchoCanceller? = null
    @Volatile
    private var loadFailed = !mode.usesNeural
    private var closed = false
    private var broken = false

    // Stats for the periodic line.
    private var framesSeen = 0
    private var playbackFrames = 0
    private var micPower = 0.0
    private var refPower = 0.0
    private var outPower = 0.0

    init {
        if (mode.usesNeural && neuralLoader != null) {
            thread(name = "NeuralAEC-load", isDaemon = true) {
                val started = System.nanoTime()
                val canceller = try {
                    neuralLoader()
                } catch (t: Throwable) {
                    Timber.w("NeuralAEC: not available, using WebRTC's echo canceller instead: ${t.message ?: t.javaClass.simpleName}")
                    loadFailed = true
                    fallbacks++
                    null
                }
                if (canceller != null) {
                    var keep = false
                    synchronized(this) {
                        if (!closed) {
                            loaded = canceller
                            keep = true
                        }
                    }
                    if (keep) {
                        Timber.i("NeuralAEC: LocalVQE loaded in ${(System.nanoTime() - started) / 1_000_000} ms")
                    } else {
                        canceller.close()
                    }
                }
            }
        } else if (mode.usesNeural) {
            loadFailed = true
        }
    }

    /**
     * Takes the microphone frames just read, whose last sample was recorded at [captureEndNanos],
     * and returns them with the neural canceller applied (or as they are). Always the same length.
     */
    @Synchronized
    fun process(input: ShortArray, captureEndNanos: Long): ShortArray {
        if (closed || broken) return input
        return try {
            processFrames(input, captureEndNanos)
        } catch (t: Throwable) {
            // Never into the microphone path: from now on, the reference as it is, to AEC3 only.
            Timber.e(t, "EchoCanceller: failed, carrying on with WebRTC's echo canceller and the reference as it comes")
            broken = true
            fallbacks++
            neural?.let { closeQuietly(it) }
            neural = null
            input
        }
    }

    private fun processFrames(input: ShortArray, captureEndNanos: Long): ShortArray {
        val frames = input.size / FRAME
        val samples = frames * FRAME
        ensureSize(input.size)
        if (frames == 0) {
            audibleFrames = 0
            aec3Ref.fill(0)
            return input
        }
        audibleFrames = try {
            reader.read(refRaw, frames, captureEndNanos, LEAD_FRAMES)
        } catch (t: Throwable) {
            Timber.w(t, "EchoCanceller: reading the reference failed")
            refRaw.fill(0, 0, samples)
            0
        }

        if (neural == null) loaded?.let { neural = it }
        val n = neural?.takeUnless { it.fellBack }
        val out = if (n != null) ShortArray(input.size) else input
        for (f in 0 until frames) {
            val off = f * FRAME
            aligner.process(input, off, refRaw, off, aligned, off, FRAME)
            val refFramePower = NeuralEchoCanceller.power(aligned, off)
            if (n != null) {
                try {
                    n.process(input, off, aligned, off, refFramePower > AUDIBLE_POWER, out, off)
                } catch (t: Throwable) {
                    n.giveUp("it failed: ${t.message ?: t.javaClass.simpleName}")
                    System.arraycopy(input, off, out, off, FRAME)
                }
            }
            // The aligned reference 30 ms late, kept running so it is ready when needed.
            for (i in 0 until FRAME) lateRing[((lateAt + i) and (LATE_RING - 1L)).toInt()] = aligned[off + i]
            lateAt += FRAME
            if (refFramePower > AUDIBLE_POWER) {
                playbackFrames++
                micPower += NeuralEchoCanceller.power(input, off)
                refPower += refFramePower
                outPower += NeuralEchoCanceller.power(out, off)
            }
        }
        // Any part of a frame is passed through as it is.
        if (n != null && samples < input.size) System.arraycopy(input, samples, out, samples, input.size - samples)
        if (n != null && n.fellBack) {
            fallbacks++
            neural = null
            loadFailed = true
            closeQuietly(n)
        }

        fillAec3Reference(frames, neuralRunning = n != null && neural != null)
        framesSeen += frames
        if (framesSeen >= STATS_FRAMES) logStats()
        return out
    }

    private fun fillAec3Reference(frames: Int, neuralRunning: Boolean) {
        val samples = frames * FRAME
        when {
            mode == EchoCancellerMode.NEURAL && !loadFailed -> aec3Ref.fill(0)
            mode == EchoCancellerMode.NEURAL_THEN_WEBRTC && neuralRunning && samples + HopAdapter.LATENCY <= LATE_RING -> {
                val start = lateAt - samples - HopAdapter.LATENCY
                for (i in 0 until samples) {
                    val at = start + i
                    aec3Ref[i] = if (at < 0) 0 else lateRing[(at and (LATE_RING - 1L)).toInt()]
                }
            }
            else -> System.arraycopy(aligned, 0, aec3Ref, 0, samples)
        }
        if (aec3Ref.size > samples) aec3Ref.fill(0, samples, aec3Ref.size)
    }

    /**
     * The reference for WebRTC's echo canceller, for the frames last passed to [process]: copies
     * [frames] frames to [out] and returns how many of them had this app's playback in the
     * reference read.
     */
    @Synchronized
    fun aec3Reference(out: ShortArray, frames: Int): Int {
        if (broken) return reader.read(out, frames)
        val samples = minOf(frames * FRAME, aec3Ref.size, out.size)
        System.arraycopy(aec3Ref, 0, out, 0, samples)
        if (samples < frames * FRAME) out.fill(0, samples, minOf(out.size, frames * FRAME))
        return audibleFrames
    }

    private fun ensureSize(size: Int) {
        if (refRaw.size < size) {
            refRaw = ShortArray(size)
            aligned = ShortArray(size)
            aec3Ref = ShortArray(size)
        }
    }

    private fun logStats() {
        if (playbackFrames > 0) {
            val n = neural
            val t = n?.takeTimings()
            val neuralPart = when {
                !mode.usesNeural -> "neural off"
                n == null && loadFailed -> "neural not in use"
                n == null -> "neural loading"
                t == null -> "neural idle"
                else -> "neural %.2f ms avg, %.2f ms p95 CPU per 16 ms hop (%d hops)".format(t.avgCpuMs, t.p95CpuMs, t.hops)
            }
            Timber.i(
                "EchoCanceller: $mode, %d s playing, mic %.1f dBFS, ref %.1f dBFS, out %.1f dBFS, delay %.1f ms (estimate %s, confidence %.1f, %d changes), %s, %d fallbacks".format(
                    playbackFrames / 100,
                    NeuralEchoCanceller.db(micPower / playbackFrames),
                    NeuralEchoCanceller.db(refPower / playbackFrames),
                    NeuralEchoCanceller.db(outPower / playbackFrames),
                    aligner.delaySamples / 16.0,
                    if (aligner.estimateSamples < 0) "none" else "%.1f ms".format(aligner.estimateSamples / 16.0),
                    aligner.confidence,
                    aligner.changes,
                    neuralPart,
                    fallbacks,
                )
            )
        } else {
            neural?.takeTimings()
        }
        framesSeen = 0
        playbackFrames = 0
        micPower = 0.0
        refPower = 0.0
        outPower = 0.0
    }

    override fun close() {
        val toClose = synchronized(this) {
            if (closed) return
            closed = true
            val n = neural ?: loaded
            neural = null
            loaded = null
            n
        }
        toClose?.let { closeQuietly(it) }
    }

    private fun closeQuietly(n: NeuralEchoCanceller) {
        runCatching { n.close() }.onFailure { Timber.w(it, "NeuralAEC: error releasing the model") }
    }

    companion object {
        const val FRAME = EchoReference.FRAME_SAMPLES

        /** How far ahead of the capture the reference is read (40 ms), for the aligner. */
        const val LEAD_FRAMES = 4

        /** Reference power per sample over -65 dBFS counts as playing. */
        private const val AUDIBLE_POWER = 340.0

        private const val LATE_RING = 16_384

        /** 30 s of capture. */
        private const val STATS_FRAMES = 3_000

        /** Times the neural canceller couldn't be used or gave up, since the app started. */
        @Volatile
        var fallbacks = 0
            private set
    }
}
