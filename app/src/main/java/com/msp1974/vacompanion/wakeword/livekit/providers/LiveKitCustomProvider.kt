package com.msp1974.vacompanion.wakeword.livekit.providers

import com.msp1974.vacompanion.wakeword.WakeWordProvider
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import timber.log.Timber
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.forEachDirectoryEntry
import kotlin.io.path.name

/**
 * LiveKit wake word models downloaded from Home Assistant (custom/wakewords/livekit/<name>.onnx).
 */
class LiveKitCustomProvider(
    val path: Path,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO
) : WakeWordProvider {
    override suspend fun get(): List<WakeWordWithId> = withContext(dispatcher) {
        if (!path.exists()) return@withContext emptyList()
        buildList {
            path.forEachDirectoryEntry("*${LiveKitAssetProvider.ONNX_EXT}") { file ->
                val model = file.name
                runCatching {
                    val wakeWord = LiveKitAssetProvider.wakeWordFor(model)
                    add(WakeWordWithId(LiveKitAssetProvider.idFor(model), wakeWord) { loadModel(wakeWord.model) })
                }.onFailure {
                    Timber.e(it, "Error loading wake word: $model")
                }
            }
        }
    }

    private suspend fun loadModel(model: String): ByteBuffer = withContext(dispatcher) {
        val file = File(path.toAbsolutePath().toString(), model)
        try {
            ByteBuffer.wrap(file.readBytes())
        } catch (e: Exception) {
            error("Could not load model $model: $e")
        }
    }
}
