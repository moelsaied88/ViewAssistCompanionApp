package com.msp1974.vacompanion.wakeword.livekit

/**
 * Streams audio through one LiveKit wake word model, 80 ms at a time.
 *
 * Audio of any length is buffered into frames of [FRAME_SAMPLES]; each full frame runs one step of
 * the model, whose state outputs feed the next step. As in training, the state starts at zero and
 * is warmed up on [warmupFrames] frames of silence; [reset] returns to that warm state.
 *
 * This is a port of the reference runtime's streaming loop (livekit-wakeword, Apache-2.0) and has
 * no Android or onnxruntime dependency of its own.
 */
class LiveKitWakeWordStream(
    private val session: LiveKitModelSession,
    warmupFrames: Int = WARMUP_FRAMES,
) : AutoCloseable {

    private var state: Map<String, StateTensor> = session.initialState()
    private val warmState: Map<String, StateTensor>
    private val pending = FloatArray(FRAME_SAMPLES)
    private var pendingCount = 0

    init {
        val silence = FloatArray(FRAME_SAMPLES)
        repeat(warmupFrames) { step(silence) }
        warmState = state
    }

    /** Samples buffered towards the next frame. */
    val pendingSamples: Int get() = pendingCount

    /** Forgets all audio heard so far: back to the warm state, with nothing pending. */
    fun reset() {
        state = warmState
        pendingCount = 0
    }

    /** Feeds 16-bit PCM; see [feed]. */
    fun feed(audio: ShortArray): Float? {
        val samples = FloatArray(audio.size)
        for (i in audio.indices) samples[i] = audio[i] / PCM16_SCALE
        return feed(samples)
    }

    /**
     * Feeds the next mono 16 kHz audio, values in [-1, 1], any length. Returns the highest score
     * among the frames it completed, or null when it completed none.
     */
    fun feed(audio: FloatArray): Float? {
        var best: Float? = null
        var offset = 0
        while (offset < audio.size) {
            val take = minOf(FRAME_SAMPLES - pendingCount, audio.size - offset)
            System.arraycopy(audio, offset, pending, pendingCount, take)
            pendingCount += take
            offset += take
            if (pendingCount == FRAME_SAMPLES) {
                val score = step(pending.copyOf())
                pendingCount = 0
                best = if (best == null) score else maxOf(best, score)
            }
        }
        return best
    }

    private fun step(chunk: FloatArray): Float {
        val result = session.step(chunk, state)
        state = result.state
        return result.score
    }

    override fun close() {
        session.close()
    }

    companion object {
        /** 80 ms at 16 kHz: the model's input size. */
        const val FRAME_SAMPLES = 1280

        /** 2 s of silence: the state every stream starts from. */
        const val WARMUP_FRAMES = 25

        /** int16 PCM to [-1, 1]. */
        const val PCM16_SCALE = 32768f
    }
}
