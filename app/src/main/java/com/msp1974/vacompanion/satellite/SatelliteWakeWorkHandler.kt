package com.msp1974.vacompanion.satellite

import android.Manifest
import android.content.Context
import com.msp1974.vacompanion.audio.AudioThreads
import com.msp1974.vacompanion.audio.ReplyEvidence
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.MicrophoneAudioStream
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.device.AmbientLight
import com.msp1974.vacompanion.device.CloseTalkInDark
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Permissions
import com.msp1974.vacompanion.wakeword.DetectionRearmGate
import com.msp1974.vacompanion.wakeword.WakeWordEngine
import com.msp1974.vacompanion.wakeword.WakeWordEngineModel
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.cancellable
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import timber.log.Timber
import kotlin.collections.set
import kotlin.time.Duration.Companion.milliseconds

enum class WakeWordHandlerState {
    STOPPED,
    STARTING,
    RUNNING,
    STOPPING
}

// A delayed room vote or interruption must still belong to the original listening session.
class WakeSession internal constructor(
    val generation: Long,
    private val microphone: MicrophoneAudioStream,
    private val sameListener: () -> Boolean,
) {
    fun isCurrent() = microphone.generation == generation && sameListener()
}

interface IWakeWordHandler {
    fun onStateChange(state: WakeWordHandlerState)
    suspend fun onAudio(audio: WakeWordEngineProvider.AudioResult.Audio)
    suspend fun onWakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession)

    // The score came close to the threshold without reaching it (see NearMissGate), with the
    // calibrated mic level. Only while no reply is playing.
    suspend fun onNearMiss(detection: WakeWordEngineProvider.WakeWordDetection, levelDb: Float?, session: WakeSession) {}

    // "Close talk in the dark" (see CloseTalkInDark): whether a score just under the threshold may
    // count as the wake word right now. False while muted, responding or already deciding.
    fun closeTalkAllowed(): Boolean = false
    fun canVerifyPlayback(): Boolean = false
    fun verifiedReplyId(): Long? = null

    suspend fun onStopWordDetected(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession)

    fun onDiagnostics(level: Float, lastDetectionLevel: Float)

    // While barge-in is listening over the assistant's reply: how much is added to the wake word
    // threshold then (the "Interrupt sensitivity margin" setting, 0 by default), so the reply's
    // own voice can be kept from waking the device. Null when no reply is playing or barge-in is off.
    fun bargeInMargin(): Float? = null

    // Called when the wake word engine's audio/detection loop ends on its own (an uncancelled
    // exception), as opposed to being stopped deliberately via stop(). The caller decides
    // whether/how to recover (see issue #65 - previously nothing did, leaving capture dead).
    fun onEngineFailure(error: Throwable)
}

abstract class SatelliteWakeWorkHandler(
    val context: Context,
    val deviceManager: DeviceManager,
    val scope: CoroutineScope,
    val microphone: MicrophoneAudioStream,
): IWakeWordHandler {

    companion object {
        // Safety-net ceiling for stop() to actually observe the old engine's native teardown
        // (AudioRecord/detector/JNI microfrontend release) completing before returning. Should
        // comfortably cover normal teardown time; if it's hit, that's a real problem worth
        // surfacing (see stop()), not silently ignoring.
        private const val STOP_TIMEOUT_MS = 1000L

        // A raised (barge-in) threshold never goes above this, so a detection stays possible.
        private const val MAX_BOOSTED_THRESHOLD = 0.99f

        // During a reply, wake word scores this far below the threshold or closer are logged (at
        // most once per [BARGE_IN_LOG_INTERVAL_MS]), to tune the barge-in margin by.
        private const val BARGE_IN_LOG_BELOW = 0.15f
        private const val BARGE_IN_LOG_INTERVAL_MS = 1000L
    }

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo
    val firebase = FirebaseManager.getInstance(context)

    // Keep the collector alive through cooldown without advertising an operating microphone.
    val state: WakeWordHandlerState
        get() = if (lifecycle == WakeWordHandlerState.RUNNING && microphone.exhausted.value)
            WakeWordHandlerState.STOPPED else lifecycle

    @Volatile private var lifecycle = WakeWordHandlerState.STOPPED
        set(value) {
            field = value
            onStateChange(state)
        }

    // The coroutine running start() and observing recorder availability.
    private var handlerJob: Job? = null
    // The coroutine collecting the engine's audio/detection flow, launched from within handlerJob.
    private var wakeWordJob: Job? = null
    @Volatile var listensForWake = false
        private set
    @Volatile var engine: WakeWordEngine? = null
        private set

    // Identity matters even when a quick mute and unmute are conflated by StateFlow.
    private class Listening(val muted: Boolean)
    private val listening = MutableStateFlow(Listening(config.isMuted))
    val muted: Boolean get() = listening.value.muted

    fun setMuted(value: Boolean) {
        if (muted != value) listening.value = Listening(value)
    }

    private var holdDetectionLevelJob: Job? = null
    private var lastWakeWordDetectionScore = 0f
    private val detectionCooldowns = mutableMapOf<String, Long>()
    private val rearmGate = DetectionRearmGate() // REARM-FILTER
    private val nearMissGate = NearMissGate()
    private val detectionCooldownMs: Long = 2000L
    private var lastWakeDetectionTimestamp = 0L
    private var lastBoostLogMs = 0L

    private fun hasRecordAudioPermission(): Boolean =
        Permissions(context, deviceManager).hasPermission(Manifest.permission.RECORD_AUDIO)

    suspend fun run() {
        if (config.wakeWordEngine != "none" && !hasRecordAudioPermission()) {
            Timber.w("Not starting wake word engine - RECORD_AUDIO permission not granted")
            lifecycle = WakeWordHandlerState.STOPPED
            return
        }
        val startTime = System.currentTimeMillis()
        handlerJob = scope.launch (context = Dispatchers.Default) {
            start()
        }
        withTimeout(5000.milliseconds) {
            try {
                while (lifecycle != WakeWordHandlerState.RUNNING) {
                    delay(100.milliseconds)
                }
                Timber.d("Wake word detection started in ${System.currentTimeMillis() - startTime}ms")
            } catch (e: Exception) {
                Timber.e("Error waiting for wake word detection to start: ${e.message.toString()}")
            }
        }
    }

    suspend fun start() {
        try {
            if (config.wakeWord != "none" && !hasRecordAudioPermission()) {
                Timber.w("Not starting wake word engine - RECORD_AUDIO permission not granted")
            } else if (config.wakeWord != "none") {
                lifecycle = WakeWordHandlerState.STARTING
                runWakeWordDetection()
            }
            lifecycle = WakeWordHandlerState.RUNNING
            microphone.exhausted.collect {
                onStateChange(state)
                onDiagnostics(0f, 0f)
            }
        } finally {
            terminateWakeWordDetection()
        }
    }

    suspend fun stop() {
        if (handlerJob != null && handlerJob!!.isActive) {
            lifecycle = WakeWordHandlerState.STOPPING
            listensForWake = false
            setMuted(true)

            try {
                withTimeout(STOP_TIMEOUT_MS.milliseconds) {
                    // Signal both jobs to cancel, then join() - join() suspends until each job
                    // has actually reached a terminal state, i.e. until its finally blocks
                    // (MicrophoneInput/detector close, WakeWordEngine.release()) have run.
                    // isActive is NOT a substitute for this: it flips false the instant cancel()
                    // is called (job enters the Cancelling state), long before cleanup finishes -
                    // polling on it let a new engine start while the old one's native audio
                    // resources were still being torn down on another thread, causing crashes.
                    wakeWordJob?.cancel()
                    handlerJob?.cancel()
                    wakeWordJob?.join()
                    handlerJob?.join()
                }
            } catch (e: Exception) {
                // The old engine's native teardown (AudioRecord/detector/JNI microfrontend) may
                // still be in flight - starting a new engine now risks the same race this timeout
                // exists to prevent, so this is flagged loudly rather than silently swallowed.
                Timber.e("Wake word engine did not stop within ${STOP_TIMEOUT_MS}ms - old engine resources may still be releasing: ${e.message}")
                firebase.logException(IllegalStateException("Wake word engine stop timed out (engine=${config.wakeWordEngine})", e))
                firebase.logEvent(FirebaseManager.WAKE_WORD_ENGINE_STOP_TIMEOUT, mapOf("engine" to config.wakeWordEngine))
            } finally {
                // The collector owns release in WakeWordEngine.start's finally, even after timeout.
                engine = null
                wakeWordJob = null
                handlerJob = null
                lifecycle = WakeWordHandlerState.STOPPED
                onDiagnostics(0f, 0f)
                Timber.d("Wake word detection stopped")
            }
        }
    }


    @OptIn(ExperimentalCoroutinesApi::class)
    fun runWakeWordDetection() {
        if (!hasRecordAudioPermission()) {
            Timber.e("Unable to start wake word engine - no audio permission")
            return
        }

        if (com.msp1974.vacompanion.BuildConfig.TEST_BUILD) {
            Timber.i("Jarvis playback monitor ready (music echo and paired verification)")
            Timber.i("Jarvis reply monitor ready (voice reference and paired interruption)")
        }
        listensForWake = true
        val model = when (config.wakeWordEngine) {
            "openwakeword" -> WakeWordEngineModel.OPENWAKEWORD
            "openwakeword_rt" -> WakeWordEngineModel.OPENWAKEWORD_RT
            "livekit" -> WakeWordEngineModel.LIVEKIT
            else -> WakeWordEngineModel.MICROWAKEWORD
        }
        val wakeWord = config.wakeWord
        // Pin the provider and its input to one recorder before either the provider's
        // internal buffer or flowOn can queue a result. Cancellation releases the provider.
        val flow = listening.flatMapLatest { request ->
            if (request.muted) emptyFlow()
            else microphone.detect { epoch ->
                val detector = WakeWordEngine(context, deviceManager, model, microphone.wakeAudio(epoch))
                detector.setActiveWakeWords(listOf(wakeWord))
                detector.setActiveStopWords(listOf("stop"))
                engine = detector
                detector.start()
            }.map { (epoch, result) ->
                val session = WakeSession(epoch, microphone) {
                    listensForWake && listening.value === request && !config.isMuted
                }
                session to result
            }
        }.flowOn(AudioThreads.inference)
        wakeWordJob = scope.launch {
            try {
                flow.cancellable().collect { (session, it) ->
                    if (!session.isCurrent()) return@collect
                    when (it) {
                        is WakeWordEngineProvider.AudioResult.WakeDetected -> {
                            holdLastDetectionLevel(it.detection.score)
                            // REARM-FILTER: the rest of a word that has already been detected is not a new detection.
                            val wakeWordId = it.detection.wakeWordId
                            // The threshold in force: raised by the barge-in margin while a reply plays,
                            // otherwise lowered while someone looks at the device (look to talk, which
                            // leaves the threshold alone while a reply plays).
                            val margin = bargeInMargin()
                            val threshold = if (margin != null && margin > 0f) (config.wakeWordThreshold + margin).coerceAtMost(MAX_BOOSTED_THRESHOLD) else config.detectionThreshold
                            val playback = config.sendspinPlaying || MusicPlayerService.sInstance?.playingNow == true
                            val verifyPlayback = margin == null && playback && config.wakeWordEngine == "livekit" &&
                                PlaybackWake.eligible(it.detection.score, threshold) && !config.wakeLevelCalibration.isActive &&
                                canVerifyPlayback() && PlaybackWake.foreground(microphone.level.wakeLevels(), microphone.outputLevel.wakeLevels())
                            val replyId = if (margin != null && config.wakeWordEngine == "livekit") {
                                microphone.replyTurn()
                            } else null
                            val kind = replyId?.let { id ->
                                microphone.replyEvidence.state(id, android.os.SystemClock.elapsedRealtime())
                            } ?: ReplyEvidence.Kind.UNKNOWN
                            val self = ReplyWake.rejectEcho(kind, it.detection)
                            val direct = !self && it.detection.detected && it.detection.score >= threshold
                            val interruption = if (!direct && !self && replyId != null && it.detection.replyConfirmed &&
                                config.lookToTalkActiveThreshold == null && verifiedReplyId() == replyId) {
                                ReplyWake.recover(it.detection, kind, threshold, margin,
                                    microphone.level.wakeLevels(), microphone.outputLevel.wakeLevels(),
                                    microphone.outputLevel.clippedFraction(1440L),
                                    System.currentTimeMillis() - it.detection.timestamp, replyId)
                            } else null
                            val pair = interruption ?: if (!direct && !verifyPlayback &&
                                (it.detection.companionScore != null || it.detection.overlapScore != null ||
                                    it.detection.adaptiveScore != null ||
                                    (playback && it.detection.musicScore != null)) &&
                                margin == null && config.wakeWordEngine == "livekit" &&
                                !config.wakeLevelCalibration.isActive && canVerifyPlayback()) {
                                val raw = microphone.level.wakeLevels()
                                val clean = microphone.outputLevel.wakeLevels()
                                PlaybackWake.recoverPair(it.detection, raw, clean, playback)
                                    ?: if (config.lookToTalkActiveThreshold == null) {
                                        PlaybackWake.recoverOverlap(it.detection, config.wakeWordThreshold, raw, clean)
                                            ?: PlaybackWake.recoverAdaptive(it.detection, threshold, raw, clean, playback)
                                            ?: if (playback && config.echoCancellation && it.detection.musicScore != null &&
                                                System.currentTimeMillis() - it.detection.timestamp in 0L..240L) {
                                                PlaybackWake.recoverMusic(it.detection, threshold, raw, clean, playback,
                                                    microphone.musicEcho.recentForeground(android.os.SystemClock.elapsedRealtime()),
                                                    microphone.outputLevel.clippedFraction(1440L))?.also {
                                                        Timber.i("Jarvis music candidate supported by playback comparison")
                                                    }
                                            } else null
                                    } else null
                            } else null
                            val verifyPair = pair != null
                            val proposed = pair ?: if (verifyPlayback) it.detection.copy(verifyPlayback = true) else it.detection
                            // The first eligible frame during a visible cue uses the existing rearm,
                            // cooldown, vote, checked buffer and server. Never issue a second request.
                            val mark = proposed.cueMark
                            val attended = mark != null && margin == null && !self && !playback &&
                                wakeWordId == "hey_jarvis" && canVerifyPlayback() && session.isCurrent() &&
                                AttendedWake.claim(config, mark, session.generation)
                            val detected = direct || verifyPlayback || verifyPair || attended
                            val accepted = if (mark != null && !attended) proposed.copy(cueMark = null) else proposed
                            if (margin != null && it.detection.score >= threshold - BARGE_IN_LOG_BELOW) {
                                val now = System.currentTimeMillis()
                                if (now - lastBoostLogMs >= BARGE_IN_LOG_INTERVAL_MS) {
                                    lastBoostLogMs = now
                                    val verdict = when {
                                        self -> "speaker echo"
                                        detected -> "detected"
                                        else -> "under the threshold"
                                    }
                                    Timber.i("BargeIn: wake word score %.2f during reply, threshold %.2f (margin %.2f), %s".format(
                                        it.detection.score, threshold, margin, verdict))
                                }
                            }
                            if (!session.isCurrent()) return@collect
                            val outcome = rearmGate.onScore(wakeWordId, accepted.score, detected, threshold)
                            if (outcome == DetectionRearmGate.Outcome.RESIDUAL && rearmGate.suppressed(wakeWordId) == 1) {
                                Timber.i("Ignoring the rest of the ${it.detection.wakeWord} detection already acted on (score ${it.detection.score}); further frames are not logged")
                            }
                            // Close talk in the dark: a score just under the threshold, from very close
                            // in a dark room, is the wake word. It goes on as any detection does (same
                            // cooldown, same arbitration), so it is not also reported as a near miss.
                            val closeTalk = margin == null && outcome == DetectionRearmGate.Outcome.NOT_A_DETECTION &&
                                closeTalkWake(it.detection, threshold)
                            if (closeTalk) {
                                nearMissGate.onDetected(wakeWordId, System.currentTimeMillis())
                                detectionCooldowns[wakeWordId] = System.currentTimeMillis()
                                wakeWordDetected(accepted, session)
                            } else
                            if (margin == null && outcome == DetectionRearmGate.Outcome.NOT_A_DETECTION && !config.wakeLevelCalibration.isActive &&
                                nearMissGate.onScore(wakeWordId, it.detection.score, threshold, System.currentTimeMillis())
                            ) {
                                val nearLevel = MicLevelMonitor.calibrated(
                                    microphone.level.wakeLevels().voteDbfs(playback), config.wakeLevelOffsetDb
                                )
                                Timber.i("Near miss: ${it.detection.wakeWord} score %.2f under threshold %.2f (mic level %s)".format(
                                    it.detection.score, threshold, nearLevel?.let { l -> "%.1f dB".format(l) } ?: "unknown"))
                                onNearMiss(accepted, nearLevel, session)
                            }
                            if (outcome == DetectionRearmGate.Outcome.FRESH) { // REARM-FILTER (was: if (it.detection.detected))
                                nearMissGate.onDetected(wakeWordId, System.currentTimeMillis())
                                val ignored = rearmGate.takeSuppressed(wakeWordId)
                                if (ignored > 0) Timber.d("$ignored residual detection frame(s) of ${it.detection.wakeWord} ignored since the last detection")
                                val now = System.currentTimeMillis()
                                val lastDetection = detectionCooldowns[it.detection.wakeWordId]

                                val earlyRepeat = margin != null && direct && lastDetection != null &&
                                    config.echoCancellation && !config.isMuted && !config.wakeLevelCalibration.isActive &&
                                    ReplyOverlap.earlyRepeat(now - lastDetection, microphone.level.wakeLevels(),
                                        microphone.outputLevel.wakeLevels())
                                if (lastDetection == null || detectionCooldownMs == 0L || now - lastDetection >= detectionCooldownMs || earlyRepeat) {
                                    // Measured on the raw microphone, before gain control.
                                    val rawLevel = microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS)
                                    val micLevel = MicLevelMonitor.calibrated(rawLevel, config.wakeLevelOffsetDb)
                                    val levelText = micLevel?.let { l -> "%.1f dB".format(l) } ?: "unknown"
                                    if (config.wakeLevelCalibration.isActive) {
                                        // Calibrating: the reading is the point, so the device doesn't wake.
                                        rawLevel?.let { l -> config.wakeLevelCalibration.addReading(l) }
                                        Timber.i("Wake level calibration reading: raw ${rawLevel?.let { l -> "%.1f".format(l) }} dBFS")
                                        detectionCooldowns[it.detection.wakeWordId] = now
                                    } else {
                                        Timber.i("Wake word detected: ${it.detection.wakeWord} (mic level $levelText)")
                                        if (accepted.replyTurn != null) Timber.i("Jarvis paired interruption, requesting wake verification")
                                        else if (accepted.verifyOverlap) Timber.i("Jarvis overlap candidate, requesting wake verification")
                                        else if (verifyPair) Timber.i("Jarvis companion agreed, requesting wake verification")
                                        detectionCooldowns[it.detection.wakeWordId] = now
                                        wakeWordDetected(accepted, session)
                                    }
                                }
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.StopDetected -> {
                            holdLastDetectionLevel(it.detection.score)
                            if (it.detection.detected) {
                                Timber.d("Stop word detected: score: ${it.detection.score}")
                                val now = System.currentTimeMillis()
                                val lastDetection = detectionCooldowns[it.detection.wakeWordId]

                                if (lastDetection == null || detectionCooldownMs == 0L || now - lastDetection >= detectionCooldownMs) {
                                    onStopWordDetected(it.detection, session)
                                    if (!session.isCurrent()) return@collect
                                    BroadcastSender.sendBroadcast(
                                        context,
                                        BroadcastSender.STOP_WORD_DETECTED
                                    )
                                    detectionCooldowns[it.detection.wakeWordId] = now
                                }
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.Audio -> {
                            if (it.audio.isNotEmpty()) {
                                onAudio(it)
                            }
                        }

                        is WakeWordEngineProvider.AudioResult.AudioLevel -> {
                            if (config.diagnosticsEnabled) {
                                onDiagnostics(it.level, lastWakeWordDetectionScore)
                            }
                        }
                        is WakeWordEngineProvider.AudioResult.EngineStatus -> {
                            Timber.i("Engine status: ${it.status}")
                            if (it.status == "Started") {
                                lifecycle = WakeWordHandlerState.RUNNING
                            } else if (it.status == "Stopped") {
                                lifecycle = WakeWordHandlerState.STOPPED
                            }
                        }

                    }
                }
            } catch (e: CancellationException) {
                // Expected - stop() cancelled this job deliberately.
                throw e
            } catch (e: Exception) {
                // The engine's own loop ended on an uncaught exception rather than being
                // stopped deliberately - without this, capture died silently and permanently
                // until the app was restarted (see issue #65).
                Timber.e(e, "Wake word engine terminated unexpectedly")
                firebase.logException(e)
                listensForWake = false
                lifecycle = WakeWordHandlerState.STOPPED
                onDiagnostics(0f, 0f)
                onEngineFailure(e)
            }
        }
    }

    /**
     * "Close talk in the dark": whether [detection], whose score is under [threshold], counts as the
     * wake word (see [CloseTalkInDark]). The cheap checks come first, as this runs on every score.
     * Only on a calibrated microphone, as the level means nothing otherwise, and not within the
     * cooldown of the last detection.
     */
    private fun closeTalkWake(detection: WakeWordEngineProvider.WakeWordDetection, threshold: Float): Boolean {
        val score = detection.score
        if (score >= threshold || score < CloseTalkInDark.floor(threshold)) return false
        if (!config.closeTalkInDark || !config.wakeLevelCalibrated || config.wakeLevelCalibration.isActive) return false
        val lux = AmbientLight.lux()
        if (!CloseTalkInDark.isDark(lux)) return false
        val last = detectionCooldowns[detection.wakeWordId]
        if (last != null && System.currentTimeMillis() - last < detectionCooldownMs) return false
        if (!closeTalkAllowed()) return false
        val level = MicLevelMonitor.calibrated(
            microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb
        )
        if (!CloseTalkInDark.isWake(score, threshold, level, lux, config.closeTalkMinLevel.toFloat())) return false
        Timber.i("Close talk in the dark: ${detection.wakeWord} score %.2f under threshold %.2f counts (mic level %.1f dB, %.1f lux)".format(
            score, threshold, level, lux))
        return true
    }

    fun terminateWakeWordDetection() {

    }

    private suspend fun wakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession) {
        if (!session.isCurrent()) return
        Timber.i("${detection.wakeWord} wake word detected at ${detection.score}, threshold is ${config.detectionThreshold}")
        lastWakeDetectionTimestamp = detection.timestamp
        if (detection.cueMark == null) firebase.logEvent(
            FirebaseManager.WAKE_WORD_DETECTED, mapOf(
                "wake_word" to config.wakeWord,
                "threshold" to config.wakeWordThreshold.toString(),
                "prediction" to detection.score.toString()
            )
        )

        holdLastDetectionLevel(detection.score)
        onWakeWordDetected(detection, session)
    }

    private fun holdLastDetectionLevel(detectionLevel: Float, duration: Long = 2000) {
        if (detectionLevel > lastWakeWordDetectionScore) {
            lastWakeWordDetectionScore = detectionLevel
            if (holdDetectionLevelJob != null && holdDetectionLevelJob!!.isActive) {
                holdDetectionLevelJob?.cancel()
            }
            holdDetectionLevelJob = scope.launch {
                delay(duration.milliseconds)
                lastWakeWordDetectionScore = 0f
            }
        }
    }

}
