package com.msp1974.vacompanion.wakeword.livekit

/**
 * One state tensor of a LiveKit streaming model, held as plain arrays so the streaming logic can
 * run (and be tested) without onnxruntime. Exactly one of [floats] and [longs] is set, matching
 * the type the model declares for that input (int64 for counters, float32 for everything else).
 */
class StateTensor private constructor(
    val shape: LongArray,
    val floats: FloatArray?,
    val longs: LongArray?,
) {
    val isLong: Boolean get() = longs != null

    companion object {
        fun ofFloats(shape: LongArray, data: FloatArray) = StateTensor(shape, data, null)
        fun ofLongs(shape: LongArray, data: LongArray) = StateTensor(shape, null, data)

        /** A zero tensor of [shape]; a dimension the model leaves open (<= 0) counts as 1. */
        fun zeros(shape: LongArray, isLong: Boolean): StateTensor {
            val fixed = LongArray(shape.size) { if (shape[it] > 0) shape[it] else 1L }
            val size = fixed.fold(1L) { acc, d -> acc * d }.toInt()
            return if (isLong) ofLongs(fixed, LongArray(size)) else ofFloats(fixed, FloatArray(size))
        }
    }
}

/** What one 80 ms step of the model returns: its score and the state for the next step. */
class LiveKitStepResult(
    val score: Float,
    val state: Map<String, StateTensor>,
)

/**
 * The model behind a [LiveKitWakeWordStream]: one stateful streaming network per wake word.
 *
 * Its input `chunk` takes [LiveKitWakeWordStream.FRAME_SAMPLES] samples (80 ms of 16 kHz mono,
 * values in [-1, 1]); every other input is a state tensor. Output 0 is the score and each other
 * output `<state>_out` is the next value of input `<state>`.
 */
interface LiveKitModelSession : AutoCloseable {
    /** The zero state the model starts from, keyed by input name. */
    fun initialState(): Map<String, StateTensor>

    /** Runs one step on [chunk] from [state]. Must not change [state]'s arrays. */
    fun step(chunk: FloatArray, state: Map<String, StateTensor>): LiveKitStepResult
}
