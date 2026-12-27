package com.msp1974.vacompanion.wakeword.livekit

import android.content.res.AssetManager
import android.os.Debug
import android.os.SystemClock
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import com.msp1974.vacompanion.wakeword.openwakeword.ml.EmbeddingModel
import com.msp1974.vacompanion.wakeword.openwakeword.ml.MelSpectrogram
import com.msp1974.vacompanion.wakeword.openwakeword.ml.OnnxModelRunner
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import timber.log.Timber

/** A second opinion for the bundled phrase only. One thread owns all secondary model
 * resources. No second microphone or recorder, and no blocking of the primary stream.
 * During a bounded cooldown only LiveKit runs. No restart or second input stream.
 */
internal class JarvisCompanion(scope: CoroutineScope, assets: AssetManager, model: WakeWordWithId) {
    private class Frame(val index: Long, val at: Long, val audio: ShortArray, val score: Float, val detected: Boolean)
    class Match(val index: Long, val at: Long, val score: Float?, val overlap: Float?, val strong: Boolean, val adaptive: Float?, val music: Float?, val replyConfirmed: Boolean)
    private val incoming = Channel<Frame>(capacity = 2)
    private val result = AtomicReference<Match?>(null)
    private val session = JarvisSecondaryStatus.begin(SystemClock.elapsedRealtime())
    @Volatile private var index = 0L

    // Single-writer counters, sampled for diagnostics only. Never use for wake decisions.
    private var lastStats = -1L
    @Volatile private var wrong = 0L
    @Volatile private var full = 0L
    private var closed = 0L
    @Volatile private var closing = false
    private val terminal = AtomicReference<String?>(null)
    @Volatile private var resumeAt = 0L
    @Volatile private var suppressed = 0L
    @Volatile private var slow = 0L
    @Volatile private var lastSlowAt = -1L
    @Volatile private var lastInferenceAt = -1L
    private val peak = AtomicLong(0)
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
            finish("failed")
            Timber.w("Jarvis companion unavailable (%s), continuing with LiveKit", e.javaClass.simpleName)
        } catch (e: LinkageError) {
            finish("failed")
            Timber.w("Jarvis companion unavailable, continuing with LiveKit")
        } finally {
            finish(if (closing) "closed" else "cancelled")
            incoming.cancel()
            result.set(null)
        }
    }.also { job ->
        // A parent scope can be cancelled before the worker body starts.
        job.invokeOnCompletion { finish(if (closing) "closed" else "cancelled") }
    }

    private fun finish(reason: String) {
        if (terminal.compareAndSet(null, reason)) {
            result.set(null)
            report(SystemClock.elapsedRealtime(), reason)
        }
    }

    private fun report(now: Long, exit: String? = terminal.get()) {
        val retry = resumeAt
        val state = exit ?: when {
            now < retry -> "cooldown"
            lastInferenceAt < retry -> "starting"
            else -> "active"
        }
        JarvisSecondaryStatus.publish(
            session = session, observedAt = now, state = state, submitted = index,
            inferred = inferred, slow = slow, cooldowns = cooldowns,
            exits = if (exit == null) 0L else 1L,
            reason = exit ?: if (state == "cooldown") "overload" else null,
            suppressed = suppressed, lastInferenceAt = lastInferenceAt,
            retryAt = if (state == "cooldown") retry else -1L,
            lastSlowAt = lastSlowAt, recentMaxMs = peak.getAndSet(0)
        )
    }

    fun submit(audio: ShortArray, score: Float, detected: Boolean): Match? {
        if (closing || terminal.get() != null) return null
        val tick = ++index
        val now = SystemClock.elapsedRealtime()
        val match = result.getAndSet(null)
        val accepted = if (audio.size != 1280) {
            wrong++
            false
        } else if (now < resumeAt) {
            // No frame allocation, channel send or worker dispatch during backoff.
            suppressed++
            false
        } else {
            val sent = incoming.trySend(Frame(tick, now, audio, score, detected))
            if (sent.isClosed) closed++ else if (sent.isFailure) full++
            sent.isSuccess
        }
        if (lastStats < 0L) lastStats = now
        if (now - lastStats >= 15000L) {
            lastStats = now
            report(now)
            // Preserve the original log schema for older readers.
            val state = terminal.get() ?: "active"
            Timber.i("Jarvis secondary stats state=$state submitted=$tick wrong=$wrong full=$full closed=$closed " +
                "stale=$stale paused=${paused + suppressed} cooldowns=$cooldowns skipped=$skipped gaps=$gaps inferred=$inferred")
        }
        if (!accepted || closing || terminal.get() != null || now < resumeAt) return null
        return match?.takeIf { !detected && it.index == tick - 1 && now - it.at in 0L..160L }
    }

    // Sample only during a local comparison. Never feed this back into detection.
    // Counters are monotonic for this worker, including missed or discarded frames.
    fun comparisonStamp(): ShadowTrial.Health {
        val last = lastInferenceAt
        val now = SystemClock.elapsedRealtime()
        val healthy = !closing && terminal.get() == null && inferred >= 25L && last >= 0L &&
            now - last in 0L..180L && now >= resumeAt && last >= resumeAt &&
            (lastSlowAt < 0L || now - lastSlowAt >= 30_000L)
        return ShadowTrial.Health(cooldowns, gaps, slow,
            wrong + full + stale + skipped + suppressed + paused, healthy)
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
        val timing = SecondaryTiming()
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
            val cpuStart = Debug.threadCpuTimeNanos()
            val begin = SystemClock.elapsedRealtime()
            pcm.copyInto(pcm, 0, 1280, 1760)
            for (i in f.audio.indices) pcm[480 + i] = f.audio[i].toFloat()
            val bands = mel.computeMelSpectrogram(pcm)
            val melDone = SystemClock.elapsedRealtime()
            check(bands.size == 8)
            for (i in 0 until 68) for (j in 0 until 32) features[0][i][j][0] = features[0][i+8][j][0]
            for (i in 0 until 8) for (j in 0 until 32) features[0][68+i][j][0] = bands[i][j]
            history[0].copyInto(history[0], 0, 1, 16)
            history[0][15] = embedding.generateEmbeddings(features).single()
            val embeddingDone = SystemClock.elapsedRealtime()
            val match = agreement.observe(f.score, classifier.predictWakeWord(history), f.detected)
            // Readiness requires actual inference on uninterrupted audio. No levels,
            // speech, or detection scores in this health report.
            contiguous++
            val pulse = contiguous >= 25 && (lastReport < 0L || begin - lastReport >= 30000L)
            if (pulse) {
                Timber.i("Jarvis companion processing LiveKit frames")
                lastReport = begin
            }
            val end = SystemClock.elapsedRealtime()
            inferred++
            lastInferenceAt = end
            val elapsed = end - begin
            if (elapsed > 35L) {
                slow++
                lastSlowAt = end
                timing.slow(begin - f.at, begin, melDone, embeddingDone, end, cpuStart, Debug.threadCpuTimeNanos())
            }
            if (elapsed > peak.get()) peak.set(elapsed)
            val step = budget.observe(end, elapsed)
            when (step) {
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
                    resumeAt = budget.resumeAt
                    cooldowns++
                    // The accepts check also drains already queued frames. Require
                    // 25 contiguous fresh frames when input resumes.
                    result.set(null)
                    last = -1L
                    lastReport = -1L
                    agreement.reset()
                    contiguous = 0
                    pcm.fill(0f)
                    report(end)
                    timing.trip(cooldowns, end)
                    Timber.i("Jarvis companion cooling down, LiveKit still active")
                }
            }
            // On the secondary worker only, after the budget decision and result handoff.
            if (pulse || step == CompanionBudget.Step.COOL_DOWN) {
                timing.report(end)?.let { Timber.i(it) }
            }
        }
    }
}

/** Five most recent slow calls at each trip, never audio, scores or identities.
 * Actor-local. No per-frame allocation. CPU excludes other threads inside model runtimes.
 */
internal class SecondaryTiming {
    private class Cost {
        var queued = 0L
        var start = 0L
        var mel = 0L
        var embedding = 0L
        var tail = 0L
        var cpu = 0L
    }
    private val ring = Array(5) { Cost() }
    private var count = 0L
    private var lastTrip = -1L
    private var lastLine: String? = null

    fun slow(queueMs: Long, start: Long, melEnd: Long, embeddingEnd: Long, end: Long, cpu0: Long, cpu1: Long) {
        val row = ring[(count++ % ring.size).toInt()]
        row.queued = queueMs
        row.start = start
        row.mel = melEnd - start
        row.embedding = embeddingEnd - melEnd
        row.tail = end - embeddingEnd
        row.cpu = if (cpu0 < 0 || cpu1 < cpu0 || cpu1 == 0L) -1L else cpu1 - cpu0
    }

    fun trip(number: Long, end: Long) {
        lastTrip = end
        lastLine = if (count < ring.size) null else {
            val cpuMs = if (ring.any { it.cpu < 0 }) -1L else ring.sumOf { it.cpu } / 1_000_000
            "Jarvis secondary cost trip=$number spanMs=${end - ring.minOf { it.start }}" +
                " queueMaxMs=${ring.maxOf { it.queued }} melMs=${ring.sumOf { it.mel }}" +
                " embeddingMs=${ring.sumOf { it.embedding }} tailMs=${ring.sumOf { it.tail }} cpuMs=$cpuMs"
        }
        count = 0L
    }

    // Keep a trip visible through short log rotations. A pulse never renews its age.
    fun report(now: Long): String? {
        val line = lastLine ?: return null
        val age = now - lastTrip
        if (age !in 0L until 600_000L) {
            lastLine = null
            return null
        }
        return "$line ageMs=$age"
    }
}
