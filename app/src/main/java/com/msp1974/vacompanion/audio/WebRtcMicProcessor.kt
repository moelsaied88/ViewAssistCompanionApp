package com.msp1974.vacompanion.audio

import android.content.Context
import com.viewassist.webrtc.WebRtcApm
import timber.log.Timber
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The microphone's automatic gain control and noise suppression: WebRTC's audio processing does the
 * levelling (AGC2), noise suppression and a high-pass filter in one native pass. This is the only
 * app file that touches the `webrtc-apm` module.
 *
 * Its output level is fixed, so the `mic_gain` setting is applied afterwards with [applyGainDb].
 *
 * Echo cancellation (AEC3) takes out what this app's own players are sending to the speaker, so the
 * wake word is heard over music and speech. Their output is collected by [EchoReference], and for
 * every 10 ms capture frame the matching reference frame is fed in first ([EchoFeed]).
 */
class WebRtcMicProcessor(
    private val processFrame: (samples: ShortArray, offset: Int) -> Int,
    private val closeNative: () -> Unit,
    // Null when echo cancellation is off.
    private val echo: EchoFeed? = null,
) : AutoCloseable {

    /** The echo canceller's side of the native module, and where its reference comes from. */
    class EchoFeed(
        val reader: EchoReference.Reader,
        val processRender: (samples: ShortArray, offset: Int) -> Int,
        val setStreamDelay: (delayMs: Int) -> Int,
        // AEC3's {ERL, ERLE, delay ms, residual echo likelihood}, or null if unavailable.
        val statistics: () -> DoubleArray? = { null },
        // Runs first: lines the reference up, runs the neural canceller if the setting uses it,
        // and gives AEC3 its reference in place of [reader].
        val stage: EchoCancellerStage? = null,
    )

    private var closed = false

    /** Whether this processor cancels the echo of the app's own playback. */
    val echoCancellation: Boolean get() = echo != null

    /** The "Echo canceller" setting this processor was started with. */
    val echoMode: EchoCancellerMode
        get() = echo?.stage?.mode ?: if (echo != null) EchoCancellerMode.WEBRTC else EchoCancellerMode.OFF

    // Reference frames for the capture frames being processed, reused between calls.
    private var reference = ShortArray(0)
    private var renderFailed = false
    private var referenceValid = false

    // Called by the same capture thread immediately after process(), before
    // applying user gain. Never act on an old reference or partial AEC frame.
    @Synchronized
    internal fun filterMusic(
        out: ShortArray, guard: MusicEcho, now: Long, source: Int, command: Boolean,
    ): MusicEcho.Report? {
        if (closed || !referenceValid || !referenceAudible) {
            guard.reset()
            return null
        }
        referenceValid = false
        return guard.filter(out, reference, now, source, command)
    }

    /**
     * Whether the last frames processed had this app's own playback in their reference, that is,
     * the device was playing something the echo canceller was taking out. "Use both microphones"
     * holds its mix still while it is ([StereoMicCombiner]).
     */
    @Volatile
    var referenceAudible = false
        private set

    // For the "AEC: ..." line logged every [STATS_FRAMES] frames while something plays.
    private val stats = AecStats()

    /**
     * Processes [input] and returns the result as a new array. WebRTC works on whole 10 ms frames,
     * so any trailing part of a frame is passed through as it is. The microphone reads in whole
     * frames, so in practice there is none.
     *
     * Serialised with [close]: the native module is not safe to use once released.
     */
    @Synchronized
    fun process(input: ShortArray, captureEndNanos: Long = System.nanoTime()): ShortArray {
        referenceValid = false
        if (closed) return input.copyOf()
        val stage = echo?.stage
        // The neural canceller (if on) goes first; what AEC3 sees and is compared with is its output.
        val captured = stage?.process(input, captureEndNanos) ?: input
        val out = captured.copyOf()
        val frames = out.size / FRAME_SAMPLES
        if (echo != null && frames > 0) {
            if (reference.size < frames * FRAME_SAMPLES) reference = ShortArray(frames * FRAME_SAMPLES)
            val audible = stage?.aec3Reference(reference, frames) ?: echo.reader.read(reference, frames)
            referenceAudible = audible > 0
        }
        var offset = 0
        while (offset + FRAME_SAMPLES <= out.size) {
            if (echo != null) {
                // The speaker's frame goes in first, keeping the two streams one frame for one.
                val render = echo.processRender(reference, offset)
                if (render != 0 && !renderFailed) {
                    renderFailed = true
                    Timber.w("AEC: WebRTC reference frame processing returned $render")
                }
                // Only a starting point: AEC3 measures the actual delay itself.
                echo.setStreamDelay(STREAM_DELAY_HINT_MS)
            }
            val result = processFrame(out, offset)
            if (result != 0) {
                Timber.w("WebRTC frame processing returned $result")
                break
            }
            if (echo != null) stats.onFrame(reference, offset, captured, out, offset)
            offset += FRAME_SAMPLES
        }
        referenceValid = echo != null && !renderFailed && offset == out.size && frames > 0
        if (echo != null && stats.framesSeen >= STATS_FRAMES) {
            stats.report(echo.statistics())?.let { Timber.i("AEC: $it") }
        }
        return out
    }

    /** The microphone's final output (after the mic gain setting), for the clipping count. */
    @Synchronized
    fun noteOutput(samples: ShortArray) {
        if (echo != null) stats.onOutput(samples)
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        runCatching { echo?.stage?.close() }
        runCatching { closeNative() }
    }

    companion object {
        /** 10 ms at 16 kHz. */
        const val FRAME_SAMPLES = 160

        /**
         * Roughly how long after a reference frame is fed in its echo reaches the capture stream:
         * the output latency plus the input latency (including the part of the 80 ms read the
         * frame sits in).
         */
        private const val STREAM_DELAY_HINT_MS = 60

        /** How often the "AEC: ..." line is logged while something plays (30 s of capture). */
        private const val STATS_FRAMES = 3_000

        /** [samples] made [gainDb] louder (or quieter, if negative), without wrapping when it clips. */
        fun applyGainDb(samples: ShortArray, gainDb: Float): ShortArray {
            if (gainDb == 0f) return samples
            val gain = 10f.pow(gainDb / 20f)
            return ShortArray(samples.size) {
                (samples[it] * gain).roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
        }

        /**
         * Starts WebRTC processing, with echo cancellation if [echoCancellation], or returns null -
         * after logging why - if it can't be started, such as on a device the native library
         * doesn't support. The microphone then carries on without gain control or noise
         * suppression.
         */
        fun create(echoCancellation: Boolean = true): WebRtcMicProcessor? =
            create(if (echoCancellation) EchoCancellerMode.WEBRTC else EchoCancellerMode.OFF, null)

        /**
         * As above, for the "Echo canceller" setting [mode]. With [context], an
         * [EchoCancellerStage] runs ahead of AEC3, loading the neural canceller if [mode] uses
         * it. AEC3 is on in every mode but [EchoCancellerMode.OFF], since it takes over when the
         * neural canceller can't run.
         */
        fun create(mode: EchoCancellerMode, context: Context?): WebRtcMicProcessor? = try {
            val echoCancellation = mode != EchoCancellerMode.OFF
            val config = WebRtcApm.Config().apply {
                aecEnabled = echoCancellation
                nsEnabled = true
                nsLevel = WebRtcApm.NsLevel.MODERATE
                agcEnabled = true
                hpfEnabled = true
                transientSuppressionEnabled = false
                vadEnabled = false
            }
            val apm = WebRtcApm(config)
            Timber.i("WebRTC audio processing started")
            val echo = if (echoCancellation) {
                Timber.i("AEC: echo canceller $mode (AEC3 on), reference from this app's players (EchoRef)")
                val reader = EchoReference.shared.newReader()
                val stage = context?.applicationContext?.let { app ->
                    EchoCancellerStage(mode, reader, if (mode.usesNeural) ({ LocalVqeLoader.load(app) }) else null)
                }
                EchoFeed(reader, apm::processRenderStream, apm::setStreamDelay, apm::getEchoStatistics, stage)
            } else {
                Timber.i("AEC: WebRTC echo cancellation off")
                null
            }
            WebRtcMicProcessor(apm::processCaptureStream, apm::close, echo)
        } catch (t: Throwable) {
            // Includes UnsatisfiedLinkError, which is an Error, not an Exception.
            Timber.e(t, "WebRTC audio processing is not available on this device")
            null
        }
    }
}
