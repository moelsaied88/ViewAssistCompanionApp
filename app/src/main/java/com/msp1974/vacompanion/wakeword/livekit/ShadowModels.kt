package com.msp1974.vacompanion.wakeword.livekit

import android.content.res.AssetManager
import com.example.microfeatures.MicroFrontend
import com.msp1974.vacompanion.utils.loadAssetAsDirectBuffer
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import com.msp1974.vacompanion.wakeword.openwakeword.ml.EmbeddingModel
import com.msp1974.vacompanion.wakeword.openwakeword.ml.MelSpectrogram
import com.msp1974.vacompanion.wakeword.openwakeword.ml.OnnxModelRunner
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt
import org.tensorflow.lite.DataType
import org.tensorflow.lite.Interpreter

/** One worker owns this instance for one contiguous run. Discard it on any gap or failure. */
internal class ShadowModels(
    assets: AssetManager,
    primary: WakeWordWithId,
    other: WakeWordWithId,
    micro: WakeWordWithId,
) : AutoCloseable {
    private val resources = mutableListOf<AutoCloseable>()
    private fun <T : AutoCloseable> own(value: T): T = value.also { resources.add(it) }
    private var closed = false

    private val live: OnnxLiveKitSession
    private val direct = FloatArray(1280)
    private val delayed = FloatArray(1280)
    private var first = emptyMap<String, StateTensor>()
    private var second = emptyMap<String, StateTensor>()

    private val mel: MelSpectrogram
    private val embedding: EmbeddingModel
    private val classifier: OnnxModelRunner
    // Two independent, causal histories. Only the stateless model runners are shared.
    // Each history advances once per complete 80 ms of input on the same worker.
    private val open = OpenHistory()
    private val shifted = OpenHistory()
    private val halfFrame = ShortArray(640)
    private val staggered = ShortArray(1280)

    private class OpenHistory {
        private val pcm = FloatArray(1760)
        private val features = Array(1) { Array(76) { Array(32) { floatArrayOf(1f) } } }
        private val history = Array(1) { Array(16) { FloatArray(96) } }
        private val support = FloatArray(3)
        private var steps = 0

        fun score(frame: ShortArray, mel: MelSpectrogram, embedding: EmbeddingModel,
                  classifier: OnnxModelRunner): Float {
            pcm.copyInto(pcm, 0, 1280, 1760)
            for (i in frame.indices) pcm[480 + i] = frame[i].toFloat()
            val bands = mel.computeMelSpectrogram(pcm)
            check(bands.size == 8 && bands.all { it.size == 32 })
            val rows = features[0]
            for (i in 0 until 68) for (j in 0 until 32) rows[i][j][0] = rows[i + 8][j][0]
            for (i in 0 until 8) for (j in 0 until 32) rows[68 + i][j][0] = bands[i][j]
            val vector = embedding.generateEmbeddings(features).single()
            check(vector.size == 96 && vector.all { it.isFinite() })
            history[0][0].fill(0f)
            history[0].copyInto(history[0], 0, 1, 16)
            history[0][15] = vector
            val raw = classifier.predictWakeWord(history)
            check(raw in 0f..1f)
            support[steps++ % 3] = raw
            return if (steps < 3) 0f else minOf(raw, support.sum() / 3f)
        }

        fun clear() {
            pcm.fill(0f)
            for (row in features[0]) for (cell in row) cell.fill(0f)
            history[0].forEach { it.fill(0f) }
            support.fill(0f)
            steps = 0
        }
    }

    private val frontend: MicroFrontend
    private val interpreter: Interpreter
    private val chunk = ByteBuffer.allocateDirect(320).order(ByteOrder.nativeOrder())
    private val input = ByteBuffer.allocateDirect(120).order(ByteOrder.nativeOrder())
    private val output = arrayOf(ByteArray(1))
    private val inputScale: Float
    private val inputZero: Int
    private val outputScale: Float
    private val outputZero: Int
    private val rolling = FloatArray(5)
    private var predictions = 0

    init {
        try {
            // Replace all provider callbacks. Never execute a custom or document loader.
            fun pinned(word: WakeWordWithId, engine: String): WakeWordWithId {
                require(word.id == "hey_jarvis" && word.wakeWord.model == "hey_jarvis.onnx")
                return word.copy(load = {
                    assets.open("$engine/wakeWords/hey_jarvis.onnx").use { ByteBuffer.wrap(it.readBytes()) }
                })
            }
            require(micro.id == "hey_jarvis" && micro.wakeWord.model == "hey_jarvis.tflite")
            live = own(OnnxLiveKitSession(pinned(primary, "livekit")))
            // LiveKit state is explicit. Both clocks start from the same immutable warm state.
            first = live.initialState()
            repeat(LiveKitWakeWordStream.WARMUP_FRAMES) { first = live.step(direct, first).state }
            second = first
            mel = own(MelSpectrogram(assets))
            embedding = own(EmbeddingModel(assets))
            classifier = own(OnnxModelRunner(pinned(other, "openwakeword")))
            frontend = own(MicroFrontend())
            val model = assets.loadAssetAsDirectBuffer("microwakeword/wakeWords/hey_jarvis.tflite")
            interpreter = own(Interpreter(model, Interpreter.Options().apply { setNumThreads(1) }))
            interpreter.allocateTensors()
            val src = interpreter.getInputTensor(0)
            val dst = interpreter.getOutputTensor(0)
            check(src.dataType() == DataType.INT8 && src.shape().contentEquals(intArrayOf(1, 3, 40)))
            check(dst.dataType() == DataType.UINT8 && dst.shape().contentEquals(intArrayOf(1, 1)))
            inputScale = src.quantizationParams().scale
            inputZero = src.quantizationParams().zeroPoint
            outputScale = dst.quantizationParams().scale
            outputZero = dst.quantizationParams().zeroPoint
            check(inputScale > 0f && outputScale > 0f)
        } catch (failure: Throwable) {
            close()
            throw failure
        }
    }

    fun score(frame: ShortArray): FloatArray {
        check(!closed)
        require(frame.size == 1280)
        direct.copyInto(delayed, 0, 640, 1280)
        for (i in frame.indices) direct[i] = frame[i] / LiveKitWakeWordStream.PCM16_SCALE
        direct.copyInto(delayed, 640, 0, 640)
        val a = live.step(direct, first).also { first = it.state }.score
        val b = live.step(delayed, second).also { second = it.state }.score

        // Previous final 40 ms + current first 40 ms. Never look ahead, save audio or
        // combine scores before each independent three-step support test has run.
        halfFrame.copyInto(staggered)
        frame.copyInto(staggered, 640, 0, 640)
        frame.copyInto(halfFrame, 0, 640, 1280)
        val main = open.score(frame, mel, embedding, classifier)
        val offset = shifted.score(staggered, mel, embedding, classifier)
        staggered.fill(0)
        return floatArrayOf(a, b, main, microScore(frame), offset).also { scores ->
            check(scores.all { it in 0f..1f })
        }
    }

    // Eight 10 ms hops may complete two or three predictions. Ignore incomplete
    // feature batches and return the best complete rolling mean within this frame.
    private fun microScore(frame: ShortArray): Float {
        var best = 0f
        for (start in frame.indices step 160) {
            chunk.asShortBuffer().put(frame, start, 160)
            val result = frontend.processSamples(chunk)
            check(result.samplesRead == 160)
            if (result.features.isEmpty()) continue
            check(result.features.size == 40)
            // Preserve TensorBufferUint8's rounding and narrowing, including ties.
            for (x in result.features) {
                input.put((x / inputScale + inputZero).roundToInt().toByte())
            }
            if (input.hasRemaining()) continue
            input.flip()
            interpreter.run(input, output)
            input.clear()
            val value = ((output[0][0].toInt() and 255) - outputZero) * outputScale
            check(value in 0f..1f)
            rolling[predictions++ % 5] = value
            if (predictions >= 5) best = maxOf(best, rolling.sum() / 5f)
        }
        return best
    }

    override fun close() {
        if (closed) return
        closed = true
        direct.fill(0f)
        delayed.fill(0f)
        for (state in listOf(first, second)) for (tensor in state.values) {
            tensor.floats?.fill(0f)
            tensor.longs?.fill(0L)
        }
        open.clear()
        shifted.clear()
        staggered.fill(0)
        halfFrame.fill(0)
        rolling.fill(0f)
        output[0].fill(0)
        for (buffer in listOf(chunk, input)) {
            buffer.clear()
            while (buffer.hasRemaining()) buffer.put(0)
        }
        for (i in resources.indices.reversed()) runCatching { resources[i].close() }
        resources.clear()
    }
}
