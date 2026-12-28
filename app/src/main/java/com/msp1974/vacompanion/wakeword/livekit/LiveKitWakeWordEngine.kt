package com.msp1974.vacompanion.wakeword.livekit

import android.content.Context
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.wakeword.WakeWordEngineModel
import kotlinx.coroutines.coroutineScope
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.audio.MicReport
import com.msp1974.vacompanion.audio.PlaybackWindow
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flow
import timber.log.Timber

/**
 * Wake word detection with LiveKit WakeWord models (https://github.com/livekit/livekit-wakeword):
 * one stateful streaming ONNX model per wake word, run every 80 ms on 16 kHz audio.
 *
 * Scores are calibrated so that 0.5 is the intended default threshold. They are compared with
 * [APPConfig.wakeWordThreshold] (0..1) the same way as the other engines' scores.
 */
class LiveKitWakeWordEngine(
    val context: Context,
    val deviceManager: DeviceManager,
    val activeWakeWords: List<String>,
    val availableWakeWords: List<WakeWordWithId>,
    private val audio: Flow<ShortArray>,
    muted: Boolean = false,
    private val detectionCooldownMs: Long = 2000L,
    private val streamFactory: (WakeWordWithId) -> LiveKitWakeWordStream = { wakeWord ->
        LiveKitWakeWordStream(OnnxLiveKitSession(wakeWord))
    },
) : WakeWordEngineProvider() {

    private val config: APPConfig = deviceManager.config
    private val audioDSP = AudioDSP()

    private val streams = linkedMapOf<WakeWordWithId, LiveKitWakeWordStream>()
    private val lastScores = mutableMapOf<String, Float>()
    private val lastDetections = mutableMapOf<String, Long>()

    init {
        require(activeWakeWords.isNotEmpty()) { "At least one wake word model must be provided" }
        initializeModels()
    }

    private fun getWakeWord(wakeWordId: String): WakeWordWithId? =
        availableWakeWords.firstOrNull { it.id == wakeWordId }

    private fun initializeModels() {
        activeWakeWords.forEach { wakeWordId ->
            val wakeWord = getWakeWord(wakeWordId)
            if (wakeWord != null) {
                streams[wakeWord] = streamFactory(wakeWord)
            } else {
                Timber.w("LiveKit wake word $wakeWordId is not available")
            }
        }
    }

    private val _muted = MutableStateFlow(muted)
    val muted = _muted.asStateFlow()
    override fun setMuted(value: Boolean) {
        _muted.value = value
    }

    override fun isMuted(): Boolean {
        return _muted.value
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    override fun start() = muted.flatMapLatest {
        // Unsubscribe from the microphone when muted
        if (it) emptyFlow()
        else flow {
            coroutineScope {
                val wakeWords = activeWakeWords
                val playbackWindow = if (BuildConfig.TEST_BUILD &&
                    wakeWords.singleOrNull() == "hey_jarvis") PlaybackWindow() else null
                // Audio heard before a mute says nothing about what comes after it.
                reset()
                val second = if (BuildConfig.TEST_BUILD && config.sendWakeWordAudio &&
                    wakeWords.singleOrNull() == "hey_jarvis") {
                    config.availableWakeWords?.get(WakeWordEngineModel.OPENWAKEWORD.toString())
                        ?.firstOrNull { it.id == "hey_jarvis" && it.wakeWord.model == "hey_jarvis.onnx" }
                        ?.let { JarvisCompanion(this, context.assets, it) }
                } else null
                val shadow = if (BuildConfig.MODEL_SHADOW && second != null)
                    ShadowTrial.register(context, config, getWakeWord("hey_jarvis"),
                        second::comparisonStamp, {
                            config.sendspinPlaying ||
                                com.msp1974.vacompanion.players.MusicPlayerService.sInstance?.playingNow == true
                        }) { isMuted() }
                else null
                try {
                    emit(AudioResult.EngineStatus("Started"))
                    audio.collect { frame ->
                        val frameTimestamp = System.currentTimeMillis()
                        // Skip queued frames from before a visible cue. No strong audio reference.
                        val cueTime = if (BuildConfig.ATTENDED_WAKE)
                            com.msp1974.vacompanion.satellite.AttendedWake.clock()?.readAt(frame) else null

                        if (config.diagnosticsEnabled) {
                            emit(AudioResult.AudioLevel(audioDSP.audioLevel(audioDSP.normaliseAudioBuffer(frame))))
                        }

                        // Only for the wake word recording log, which needs a rolling history
                        if (config.recordingWakewordEnabled) {
                            emit(AudioResult.Audio(frame, timestamp = frameTimestamp))
                        }

                        for (detection in processAudio(frame, frameTimestamp)) {
                            val lastScore = lastScores[detection.wakeWordId] ?: 0f
                            val paired = second?.submit(frame, detection.score, detection.detected)
                                ?.takeIf { match ->
                                    match.score != null || match.overlap != null || match.adaptive != null ||
                                        config.sendspinPlaying ||
                                        com.msp1974.vacompanion.players.MusicPlayerService.sInstance?.playingNow == true
                                }
                            shadow?.primaryStep()
                            // Count every model step, including scores below the event filter.
                            playbackWindow?.observe(
                                frame, android.os.SystemClock.elapsedRealtime(),
                                !isMuted() && MicReport.playbackEnabled(config),
                                primary = detection.score, matched = paired != null,
                            )?.let { android.util.Log.i("JarvisPlayback", "detector $it") }
                            if (paired != null || detection.score > 0.1f || lastScore > 0.1f) {
                                if (detection.wakeWordId in wakeWords) {
                                    val marked = if (cueTime != null && detection.wakeWordId == "hey_jarvis" &&
                                        detection.score in 0.50f..1f &&
                                        com.msp1974.vacompanion.satellite.AttendedWake.active()) {
                                        detection.copy(cueMark = com.msp1974.vacompanion.satellite.CueMark(
                                            cueTime, detection.score))
                                    } else detection
                                    emit(AudioResult.WakeDetected(
                                        if (paired == null) marked else marked.copy(
                                            companionScore = paired.score, overlapScore = paired.overlap,
                                            strongOverlap = paired.strong, adaptiveScore = paired.adaptive,
                                            musicScore = paired.music, replyConfirmed = paired.replyConfirmed,
                                        )
                                    ))
                                }
                            }
                            lastScores[detection.wakeWordId] = detection.score
                        }
                        shadow?.offer(frame)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RuntimeException) {
                    // Rethrow after logging - SatelliteWakeWorkHandler catches this to trigger
                    // recovery (see issue #65).
                    Timber.e("Runtime exception thrown by wake word engine: $e")
                    throw e
                } finally {
                    shadow?.close()
                    second?.close()
                    emit(AudioResult.EngineStatus("Stopped"))
                }
            }
        }
    }

    /**
     * Runs [frame] through every model. Returns one detection per model that completed an 80 ms
     * step, scored with the highest score among the steps this frame completed.
     */
    fun processAudio(frame: ShortArray, timestamp: Long = System.currentTimeMillis()): List<WakeWordDetection> {
        val detections = mutableListOf<WakeWordDetection>()
        for ((wakeWord, stream) in streams) {
            val score = stream.feed(frame) ?: continue
            // The threshold in force: lowered while someone looks at the device (look to talk).
            val detected = score >= config.detectionThreshold
            if (detected) onDetected(wakeWord.id, stream, timestamp)
            detections.add(
                WakeWordDetection(
                    wakeWord.id,
                    wakeWord.wakeWord.wake_word,
                    detected,
                    score,
                    timestamp = timestamp
                )
            )
        }
        return detections
    }

    /**
     * After a detection the model starts again from its warm state, as the reference runtime
     * does, so the rest of the same utterance doesn't keep scoring. Within [detectionCooldownMs]
     * of that the stream is left alone.
     */
    private fun onDetected(wakeWordId: String, stream: LiveKitWakeWordStream, timestamp: Long) {
        val last = lastDetections[wakeWordId]
        if (last == null || timestamp - last >= detectionCooldownMs) {
            lastDetections[wakeWordId] = timestamp
            stream.reset()
        }
    }

    fun reset() {
        streams.values.forEach { it.reset() }
        lastScores.clear()
    }

    override fun release() {
        streams.values.forEach { it.close() }
        streams.clear()
    }
}
