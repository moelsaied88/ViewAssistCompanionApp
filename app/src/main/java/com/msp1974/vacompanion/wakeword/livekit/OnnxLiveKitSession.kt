package com.msp1974.vacompanion.wakeword.livekit

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.nio.FloatBuffer
import java.nio.LongBuffer

/**
 * A LiveKit streaming wake word model run by ONNX Runtime.
 */
internal class OnnxLiveKitSession(
    private val wakeWord: WakeWordWithId,
) : LiveKitModelSession {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val session: OrtSession = createSession()

    // Inputs other than the audio chunk are state; outputs after the score are "<state>_out".
    private val stateInputs: Map<String, TensorInfo> = session.inputInfo
        .filterKeys { it != CHUNK_INPUT }
        .mapValues { it.value.info as TensorInfo }
    private val stateOutputs: List<String> = session.outputNames.drop(1)

    init {
        if (CHUNK_INPUT !in session.inputNames) {
            session.close()
            throw IllegalArgumentException(
                "${wakeWord.wakeWord.model} is not a LiveKit streaming wake word model (no '$CHUNK_INPUT' input)"
            )
        }
    }

    private fun createSession(): OrtSession {
        try {
            val modelBytes = runBlocking(Dispatchers.IO) {
                val buffer = wakeWord.load()
                ByteArray(buffer.remaining()).also { buffer.get(it) }
            }
            val sessionOptions = OrtSession.SessionOptions()
            sessionOptions.setInterOpNumThreads(1)
            sessionOptions.setIntraOpNumThreads(1)
            // onnxruntime 1.27.0 on arm64 runs batch-1 convolutions through KleidiAI kernels that
            // return wrong results; older versions accept the entry and ignore it.
            sessionOptions.addConfigEntry(DISABLE_KLEIDIAI, "1")
            return env.createSession(modelBytes, sessionOptions)
        } catch (e: Exception) {
            throw RuntimeException("Failed to load LiveKit wake word model: ${wakeWord.id}", e)
        }
    }

    override fun initialState(): Map<String, StateTensor> =
        stateInputs.mapValues { (_, info) ->
            StateTensor.zeros(info.shape, isLong = info.type == OnnxJavaType.INT64)
        }

    override fun step(chunk: FloatArray, state: Map<String, StateTensor>): LiveKitStepResult {
        val inputs = LinkedHashMap<String, OnnxTensor>()
        try {
            inputs[CHUNK_INPUT] = OnnxTensor.createTensor(
                env, FloatBuffer.wrap(chunk), longArrayOf(1, chunk.size.toLong())
            )
            for ((name, tensor) in state) {
                inputs[name] = if (tensor.isLong) {
                    OnnxTensor.createTensor(env, LongBuffer.wrap(tensor.longs!!), tensor.shape)
                } else {
                    OnnxTensor.createTensor(env, FloatBuffer.wrap(tensor.floats!!), tensor.shape)
                }
            }
            session.run(inputs).use { outputs ->
                val score = (outputs.get(0) as OnnxTensor).floatBuffer.get(0)
                val next = LinkedHashMap<String, StateTensor>()
                for (outputName in stateOutputs) {
                    val tensor = outputs.get(outputName).get() as OnnxTensor
                    next[outputName.removeSuffix(STATE_OUTPUT_SUFFIX)] = toStateTensor(tensor)
                }
                return LiveKitStepResult(score, next)
            }
        } catch (e: Exception) {
            throw RuntimeException("Failed to run LiveKit wake word model: ${wakeWord.id}", e)
        } finally {
            inputs.values.forEach { it.close() }
        }
    }

    private fun toStateTensor(tensor: OnnxTensor): StateTensor {
        val shape = tensor.info.shape
        return if (tensor.info.type == OnnxJavaType.INT64) {
            val buffer = tensor.longBuffer
            StateTensor.ofLongs(shape, LongArray(buffer.remaining()).also { buffer.get(it) })
        } else {
            val buffer = tensor.floatBuffer
            StateTensor.ofFloats(shape, FloatArray(buffer.remaining()).also { buffer.get(it) })
        }
    }

    override fun close() {
        session.close()
    }

    companion object {
        const val CHUNK_INPUT = "chunk"
        const val STATE_OUTPUT_SUFFIX = "_out"
        const val DISABLE_KLEIDIAI = "mlas.disable_kleidiai"
    }
}
