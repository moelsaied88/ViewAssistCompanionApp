package com.msp1974.vacompanion.wakeword.livekit.providers

import android.content.res.AssetManager
import com.msp1974.vacompanion.utils.Helpers.Companion.capitalizeWords
import com.msp1974.vacompanion.wakeword.WakeWordProvider
import com.msp1974.vacompanion.wakeword.models.Micro
import com.msp1974.vacompanion.wakeword.models.WakeWord
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.nio.ByteBuffer

/**
 * The LiveKit wake word models bundled in the app's assets: one streaming `.onnx` per wake word.
 */
class LiveKitAssetProvider(
    private val assets: AssetManager,
    private val path: String = DEFAULT_WAKE_WORD_PATH,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : WakeWordProvider {
    override suspend fun get(): List<WakeWordWithId> = withContext(dispatcher) {
        val assetsList = assets.list(path) ?: return@withContext emptyList()
        buildList {
            for (model in assetsList.filter { it.endsWith(ONNX_EXT) }) {
                runCatching {
                    val wakeWord = wakeWordFor(model)
                    add(WakeWordWithId(idFor(model), wakeWord) { loadModel(wakeWord.model) })
                }.onFailure {
                    Timber.e(it, "Error loading wake word: $model")
                }
            }
        }
    }

    private suspend fun loadModel(model: String): ByteBuffer = withContext(dispatcher) {
        Timber.d("LOAD MODEL: $path/$model")
        try {
            assets.open("$path/$model").use { inputStream ->
                ByteBuffer.wrap(inputStream.readBytes())
            }
        } catch (e: Exception) {
            throw RuntimeException("Error loading file: $e")
        }
    }

    companion object {
        const val DEFAULT_WAKE_WORD_PATH = "livekit/wakeWords"
        const val ONNX_EXT = ".onnx"
        const val TYPE = "livekit"

        /** Display names that the default "hey_word" -> "Hey Word" conversion gets wrong. */
        private val DISPLAY_NAMES = mapOf("hey_livekit" to "Hey LiveKit")

        private val emptyMicro = Micro(
            probability_cutoff = 0f,
            sliding_window_size = 0
        )

        fun idFor(model: String): String = model.substring(0, model.lastIndexOf(ONNX_EXT))

        /** The [WakeWord] for the model file [model] (for example `hey_livekit.onnx`). */
        fun wakeWordFor(model: String): WakeWord {
            val id = idFor(model)
            return WakeWord(
                type = TYPE,
                wake_word = DISPLAY_NAMES[id] ?: id.replace("_", " ").capitalizeWords(),
                model = model,
                micro = emptyMicro
            )
        }
    }
}
