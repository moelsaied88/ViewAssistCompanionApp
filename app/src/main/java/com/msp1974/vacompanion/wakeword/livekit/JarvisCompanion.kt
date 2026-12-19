package com.msp1974.vacompanion.wakeword.livekit

import android.content.res.AssetManager
import android.os.SystemClock
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import com.msp1974.vacompanion.wakeword.openwakeword.ml.EmbeddingModel
import com.msp1974.vacompanion.wakeword.openwakeword.ml.MelSpectrogram
import com.msp1974.vacompanion.wakeword.openwakeword.ml.OnnxModelRunner
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber

/** A second opinion for the bundled phrase only. One thread owns all secondary model
 * resources. No second microphone or recorder, and no blocking of the primary stream.
 * Transient overloads cool down locally. Persistent overload falls back to LiveKit.
 */
internal class JarvisCompanion(scope: CoroutineScope, assets: AssetManager, model: WakeWordWithId) {
    private class Frame(val index: Long, val at: Long, val audio: ShortArray, val score: Float, val detected: Boolean)
    class Match(val index: Long, val at: Long, val score: Float?, val overlap: Float?, val strong: Boolean, val adaptive: Float?, val music: Float?, val replyConfirmed: Boolean)
    private val incoming = Channel<Frame>(capacity = 2)
    private val result = AtomicReference<Match?>(null)
    private var index = 0L

    // Per subscription. Only submit writes the producer counters. No submit means
    // no report. Worker counters are single-writer snapshots, not an atomic total.
    private var lastStats = -1L
    private var wrong = 0L
    private var full = 0L
    private var closed = 0L
    @Volatile private var closing = false
    @Volatile private var terminal: String? = null
    @Volatile private var stale = 0L
    @Volatile private var paused = 0L
    @Volatile private var cooldowns = 0L
    @Volatile private var skipped = 0L
    @Volatile private var gaps = 0L
    @Volatile private var inferred = 0L

    private val worker = scope.launch(Dispatchers.Default) {
        try {
            MelSpectrogram(assets).use { mel ->
                EmbeddingModel(assets).use { embedding ->
                    OnnxModelRunner(model).use { classifier ->
                        Timber.i("Jarvis companion ready")
                        process(mel, embedding, classifier)
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            terminal = "failed"
            Timber.w("Jarvis companion unavailable (%s), continuing with LiveKit", e.javaClass.simpleName)
        } catch (e: LinkageError) {
            terminal = "failed"
            Timber.w("Jarvis companion unavailable, continuing with LiveKit")
        } finally {
            incoming.cancel()
            result.set(null)
        }
    }

    fun submit(audio: ShortArray, score: Float, detected: Boolean): Match? {
        val tick = ++index
        val now = SystemClock.elapsedRealtime()
        val match = result.getAndSet(null)
        val accepted = if (audio.size != 1280) {
            wrong++
            false
        } else {
            val sent = incoming.trySend(Frame(tick, now, audio, score, detected))
            if (sent.isClosed) closed++ else if (sent.isFailure) full++
            sent.isSuccess
        }
        if (lastStats < 0L) lastStats = now
        if (now - lastStats >= 15000L) {
            lastStats = now
            val state = terminal ?: when {
                closing -> "closed"
                worker.isCancelled -> "cancelled"
                worker.isCompleted -> "closed"
                else -> "active"
            }
            Timber.i("Jarvis secondary stats state=$state submitted=$tick wrong=$wrong full=$full closed=$closed " +
                "stale=$stale paused=$paused cooldowns=$cooldowns skipped=$skipped gaps=$gaps inferred=$inferred")
        }
        if (!accepted) return null
        return match?.takeIf { !detected && it.index == tick - 1 && now - it.at in 0L..160L }
    }

    fun close() {
        closing = true
        incoming.cancel()
        worker.cancel()
        result.set(null)
    }

    private suspend fun process(mel: MelSpectrogram, embedding: EmbeddingModel, classifier: OnnxModelRunner) {
        val agreement = JarvisAgreement()
        // Reuse the 30 ms overlap, 76 mel frames and 16 embeddings. No growing PCM list.
        val pcm = FloatArray(1760)
        val features = Array(1) { Array(76) { Array(32) { floatArrayOf(1f) } } }
        val history = Array(1) { Array(16) { FloatArray(96) } }
        var last = -1L
        var lastTime = -1L
        val budget = CompanionBudget()
        var contiguous = 0
        var lastReport = -1L
        for (f in incoming) {
            if (!budget.accepts(f.at)) {
                paused++
                continue
            }
            if (SystemClock.elapsedRealtime() - f.at > 150L) {
                stale++
                continue
            }
            if (last + 1 != f.index || f.at - lastTime > 180L) {
                if (last >= 0L) {
                    if (last + 1 != f.index) skipped++
                    if (f.at - lastTime > 180L) gaps++
                }
                agreement.reset()
                contiguous = 0
                pcm.fill(0f)
                for (row in features[0]) for (cell in row) cell[0] = 1f
                history[0].forEach { it.fill(0f) }
            }
            last = f.index
            lastTime = f.at
            val begin = SystemClock.elapsedRealtime()
            pcm.copyInto(pcm, 0, 1280, 1760)
            for (i in f.audio.indices) pcm[480 + i] = f.audio[i].toFloat()
            val bands = mel.computeMelSpectrogram(pcm)
            check(bands.size == 8)
            for (i in 0 until 68) for (j in 0 until 32) features[0][i][j][0] = features[0][i+8][j][0]
            for (i in 0 until 8) for (j in 0 until 32) features[0][68+i][j][0] = bands[i][j]
            history[0].copyInto(history[0], 0, 1, 16)
            history[0][15] = embedding.generateEmbeddings(features).single()
            val match = agreement.observe(f.score, classifier.predictWakeWord(history), f.detected)
            // Readiness requires actual inference on uninterrupted audio. No levels,
            // speech, or detection scores in this health report.
            contiguous++
            if (contiguous >= 25 && (lastReport < 0L || begin - lastReport >= 30000L)) {
                Timber.i("Jarvis companion processing LiveKit frames")
                lastReport = begin
            }
            val end = SystemClock.elapsedRealtime()
            inferred++
            when (budget.observe(end, end - begin)) {
                CompanionBudget.Step.CONTINUE -> {
                    val overlap = agreement.overlapScore
                    val adaptive = agreement.adaptiveScore
                    val music = agreement.musicScore
                    if ((match != null || overlap != null || adaptive != null || music != null) && end - f.at <= 150L) {
                        result.set(Match(f.index, f.at, match, overlap, agreement.strongOverlap, adaptive, music,
                            agreement.replyConfirmed))
                    }
                }
                CompanionBudget.Step.COOL_DOWN -> {
                    cooldowns++
                    // Drain the channel without running inference. Invalidate feature
                    // history and require 25 contiguous fresh frames on the next run.
                    result.set(null)
                    last = -1L
                    lastReport = -1L
                    agreement.reset()
                    contiguous = 0
                    pcm.fill(0f)
                    Timber.i("Jarvis companion cooling down, LiveKit still active")
                }
                CompanionBudget.Step.FALL_BACK -> {
                    terminal = "budget"
                    Timber.w("Jarvis companion exceeded inference budget, continuing with LiveKit")
                    return
                }
            }
        }
    }
}
