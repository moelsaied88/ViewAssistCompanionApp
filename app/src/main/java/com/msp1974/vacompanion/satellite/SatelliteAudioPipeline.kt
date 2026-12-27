package com.msp1974.vacompanion.satellite

import android.content.Context
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.audio.CaptureTurn
import com.msp1974.vacompanion.satellite.Satellite.Companion.isoNow
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.SoundControl
import com.msp1974.vacompanion.wyoming.WyomingEvent
import com.msp1974.vacompanion.wyoming.WyomingPacket
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.yield
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

enum class PipelineStage {
    INIT,
    STARTING,
    STARTED,
    LISTENING,
    VOICE_STARTED,
    VOICE_STOPPED,
    AWAITING_RESPONSE,
    AWAITING_TTS,
    STARTING_TTS,
    STREAMING_TTS,
    COMPLETED_TTS,
    ENDED,
}

enum class PipelineStartMode {
    WAKE_WORD_DETECTED,
    REQUESTED_BY_SERVER,
    CONTINUE_CONVERSATION,
    START_STREAM_TTS
}

enum class PipelineEndReason {
    NONE,
    END_OF_PIPELINE,
    FORCE_STOPPED,
    TIMED_OUT,
    ERRORED,
    DUPLICATE_WAKEUP,
    // A follow-up request (no wake word) in which Home Assistant heard no words: ends quietly.
    NO_SPEECH,
}

interface IAudioPipeline {
    fun sendMessage(packet: WyomingPacket)
    fun onStateChange(state: PipelineStage)

    fun onRequestTranscript(pipelineId: Long, text: String)

    fun onResponseTranscript(pipelineId: Long, text: String)

    fun onErrorMessage(pipelineId: Long, text: String)

    // Level (linear 0..1) of the audio being streamed, only reported while diagnostics are on.
    fun onAudioLevel(level: Float)

    fun onFinish(reason: PipelineEndReason, continueConversation: Boolean)
}

abstract class SatelliteAudioPipeline(
    val context: Context,
    val scope: CoroutineScope,
    val config: APPConfig,
    val pipelineId: Long,
    val mediaManager: SatelliteMediaManager,
    // The shared microphone stream - subscribed to only while this pipeline is listening.
    val microphone: Flow<ShortArray>,
    // How much audio from before the wake word was detected [microphone] starts with, in ms.
    // Home Assistant is told, so it can check the wake word and leave it out of the transcript.
    val wakeWordAudioMs: Int = 0,
    // Another device answered someone else moments ago. Home Assistant refuses a wake word it heard
    // within 2 s as a duplicate, so this request names its wake word with the device's own id.
    val separateWakeUp: Boolean = false,
): IAudioPipeline {

    companion object {
        val CONTINUATION_STOP_WORDS = listOf("never mind")

        /** Home Assistant's error codes for a request in which no words were heard. */
        val NO_SPEECH_ERROR_CODES = setOf("stt-no-text-recognized")

        /**
         * Whether a pipeline in [stage] has a reply on its way or playing, so Home Assistant is
         * waiting for "played" before it counts the reply as over.
         */
        internal fun isReplyPending(stage: PipelineStage): Boolean =
            stage == PipelineStage.AWAITING_TTS ||
                stage == PipelineStage.STARTING_TTS ||
                stage == PipelineStage.STREAMING_TTS
    }

    // Set once "played" has gone to Home Assistant, so it is never sent twice.
    private val playedSent = AtomicBoolean(false)

    private val json = Json { ignoreUnknownKeys = true }
    private var pipelineRunning = CompletableDeferred<PipelineEndReason>()
    internal var captureTurn: CaptureTurn? = null
    internal val needsCapture: Boolean get() =
        pipelineStage <= PipelineStage.VOICE_STARTED && !pipelineRunning.isCompleted

    // Never send audio-stop for a failed capture. HA would finalize the prefix.
    internal fun abortCapture() {
        stoppedEarly = true
        shouldContinueConversation = false
        pipelineRunning.complete(PipelineEndReason.FORCE_STOPPED)
    }

    /** Completes once this pipeline has ended and [onFinish] has run (barge-in waits for it). */
    val finished = CompletableDeferred<Unit>()
    private var audioInMessageQueue = Channel<WyomingPacket>(capacity = 1000)
    private var micJob: Job? = null
    private val audioDSP = AudioDSP()
    private var lastRequestTranscript = ""
    private var result: PipelineEndReason = PipelineEndReason.NONE
    // Every turn needs a fresh invitation in the handled packet.
    private var shouldContinueConversation = false
    // Logs how long the spoken reply took to start, and how its audio arrived.
    private val replyTiming = ReplyTiming()

    /**
     * Started from the follow-up window (no wake word): if Home Assistant hears no words, it ends
     * quietly, with no error sound or message. Set before [run].
     */
    var isFollowUp = false

    // What the reply was, to decide whether the follow-up window opens after it.
    @Volatile private var stoppedEarly = false
    @Volatile private var replyPlayedToEnd = false
    private var replyText: String? = null
    private var replyBytes = 0L
    private var replyBytesPerMs = 0
    private var overlap: ReplyOverlap? = null
    protected open fun nearbyDuringReply(): Boolean = false
    protected open fun earlyReplyEvidence(): Boolean = false
    private var replyPeak = 0
    // Whether this reply is shown and not spoken (do not disturb); decided once, as it arrives.
    @Volatile private var replySilent: Boolean? = null

    /**
     * Whether the reply is shown as text and not spoken: do not disturb is on, the setting
     * `silent_replies_in_dnd` is on, and it answers a request (see [SilentReply.shouldSpeak]). Its
     * audio is dropped as it arrives; Home Assistant is still told it was played, so it isn't left
     * waiting. The screen is switched on so the text can be read.
     */
    private fun isReplySilent(): Boolean = replySilent ?: run {
        val silent = !SilentReply.shouldSpeak(
            dndOn = config.doNotDisturb || SoundControl.isDoNotDisturbEnabled(context),
            silentRepliesInDnd = config.silentRepliesInDnd,
            answersARequest = pipelineStartMode == PipelineStartMode.WAKE_WORD_DETECTED ||
                pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION,
        )
        replySilent = silent
        if (silent) {
            Timber.i("SilentReply: do not disturb is on, showing the reply and not speaking it [$pipelineId]")
            config.screenOn = true
            config.screenSaver = false
        }
        silent
    }

    /**
     * After a silent reply, how long to leave for reading it before listening again (continue
     * conversation); 0 after a spoken one. Read once the pipeline has ended.
     */
    val silentReplyReadMs: Long
        get() = if (replySilent == true) SilentReply.readingMs(replyText) else 0L

    @Volatile var stageStartTime: Long = System.currentTimeMillis()
    var pipelineStartMode: PipelineStartMode = PipelineStartMode.WAKE_WORD_DETECTED
    @Volatile var pipelineStage = PipelineStage.INIT
        set(value) {
            // Only allow increasing statuses
            if (value.ordinal > pipelineStage.ordinal) {
                field = value
                stageStartTime = System.currentTimeMillis()
                if (value != PipelineStage.STARTED) updateMicSubscription(value)
                onStateChange(value)
            }
        }

    val isListening
        get() = pipelineStage == PipelineStage.LISTENING || pipelineStage == PipelineStage.VOICE_STARTED

    protected val canSignalReady: Boolean
        get() = pipelineStartMode == PipelineStartMode.WAKE_WORD_DETECTED &&
            wakeWordAudioMs > 0 && pipelineStage == PipelineStage.LISTENING &&
            !stoppedEarly && !pipelineRunning.isCompleted

    private val delivery = WakeDelivery(wakeWordAudioMs, config.sampleRate)

    // RUN_PIPELINE opens HA's queue. HA may wait for a verification verdict
    // before TRANSCRIBE. Both callbacks may race, so subscribe only once.
    @Synchronized
    private fun updateMicSubscription(stage: PipelineStage) {
        if (stage == PipelineStage.LISTENING) delivery.transcribe()
        if (stage == PipelineStage.STARTED && pipelineStage != PipelineStage.STARTED) return
        if ((stage == PipelineStage.LISTENING || stage == PipelineStage.STARTED) &&
            micJob == null && !stoppedEarly && !pipelineRunning.isCompleted) {
            Timber.d("Pipeline [$pipelineId] subscribing to microphone")
            micJob = scope.launch(Dispatchers.Default) {
                delivery.forward(microphone) { frame ->
                    if (stoppedEarly || pipelineRunning.isCompleted ||
                        pipelineStage.ordinal > PipelineStage.VOICE_STARTED.ordinal) return@forward
                    sendMessage(buildAudioPacketMessage(audioDSP.shortArrayToByteBuffer(frame)))
                    if (config.diagnosticsEnabled) {
                        onAudioLevel(audioDSP.audioLevel(audioDSP.normaliseAudioBuffer(frame)))
                    }
                }
            }
        } else if (stage.ordinal > PipelineStage.VOICE_STARTED.ordinal) {
            if (micJob != null) Timber.d("Pipeline [$pipelineId] unsubscribing from microphone at stage $stage")
            micJob?.cancel()
            micJob = null
        }
    }

    private val isContinuation
        get() = pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION

    fun run(startStage: PipelineStartMode = PipelineStartMode.WAKE_WORD_DETECTED) {
        scope.launch {
            start(startStage)
        }
    }

    fun watchDogTimer() {
        scope.launch {
            val start = android.os.SystemClock.elapsedRealtime()
            while (!pipelineRunning.isCompleted && pipelineStage.ordinal < PipelineStage.STREAMING_TTS.ordinal) {
                val elapsed = android.os.SystemClock.elapsedRealtime() - start
                val expired = elapsed >= 20_000 && !replyGrace(
                    elapsed, pipelineStage in PipelineStage.AWAITING_RESPONSE..PipelineStage.STARTING_TTS,
                    System.currentTimeMillis() - stageStartTime
                )
                if (expired || hasExceededTimeInStage()) {
                    stop(PipelineEndReason.TIMED_OUT)
                    break
                }
                delay(if (elapsed < 20_000) minOf(200L, 20_000L - elapsed) else 200L)
            }
        }
    }

    fun hasExceededTimeInStage(): Boolean {
        val timeInStage: Int = ((System.currentTimeMillis() - stageStartTime) / 1000).toInt()

        return when(pipelineStage) {
            PipelineStage.STARTED -> timeInStage >  5
            PipelineStage.LISTENING -> timeInStage > if (isContinuation) 5 else 5
            PipelineStage.VOICE_STARTED -> timeInStage > 20
            PipelineStage.AWAITING_TTS -> timeInStage > 5
            else -> false
        }
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    suspend fun start(startMode: PipelineStartMode) {
        pipelineStartMode = startMode
        // Even loss before dispatch must run the finally block to release the turn.
        val job = scope.launch(Dispatchers.Default, start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
            try {
                if (captureTurn?.aborted == true) return@launch
                pipelineStage = PipelineStage.STARTING

                mediaManager.voicePlayer.start()
                scope.launch { audioInMessageHandler() }
                watchDogTimer()
                pipelineStage = PipelineStage.STARTED

                Timber.d("Starting listening pipeline at stage $pipelineStartMode: [$pipelineId]")

                when(pipelineStartMode) {
                    PipelineStartMode.WAKE_WORD_DETECTED -> {
                        sendMessage(buildDetectionMessage())
                        sendMessage(buildRunPipelineMessage(pipelineStartMode))
                        if (wakeWordAudioMs > 0) updateMicSubscription(PipelineStage.STARTED)
                    }
                    PipelineStartMode.CONTINUE_CONVERSATION -> {
                        sendMessage(buildRunPipelineMessage(pipelineStartMode))
                    }
                    PipelineStartMode.START_STREAM_TTS -> {
                        shouldContinueConversation = false
                    }

                    PipelineStartMode.REQUESTED_BY_SERVER -> {
                        shouldContinueConversation = false
                    }
                }

                awaitCancellation()
            } finally {
                //TODO: Change to audio stop
                withContext(NonCancellable) {
                    val msg = when (result) {
                        PipelineEndReason.END_OF_PIPELINE -> { "Pipeline ended normally" }
                        PipelineEndReason.FORCE_STOPPED -> { "Pipeline was terminated" }
                        PipelineEndReason.ERRORED -> { "Pipeline ended with an error" }
                        PipelineEndReason.TIMED_OUT -> { "Pipeline timed out at stage: $pipelineStage" }
                        PipelineEndReason.DUPLICATE_WAKEUP -> { "Pipeline ended due to duplicate wake up" }
                        PipelineEndReason.NO_SPEECH -> { "Pipeline ended with no words heard" }
                        else -> { "Pipeline ended for unknown reason" }
                    }
                    Timber.d("$msg [$pipelineId]")
                    try {
                        mediaManager.voicePlayer.stop()
                        pipelineStage = PipelineStage.ENDED
                        onFinish(result, shouldContinueConversation)
                    } finally {
                        finished.complete(Unit)
                    }
                }
            }
        }
        result = pipelineRunning.await()
        job.cancelAndJoin()
        Timber.d("Pipeline stopped [$pipelineId] -> $result.")
    }

    fun stop(endReason: PipelineEndReason = PipelineEndReason.FORCE_STOPPED) {
        stoppedEarly = true
        if (pipelineStage != PipelineStage.ENDED) sendMessage(buildAudioStopMessage())
        // Stopped during the reply (wave, stop word, barge-in): stop the audio and tell Home
        // Assistant it was played, or it keeps the satellite "responding" until its TTS timeout.
        if (isReplyPending(pipelineStage)) {
            runCatching { mediaManager.voicePlayer.forceStop() }
                .onFailure { Timber.w(it, "Error stopping the reply audio") }
            sendPlayedOnce()
            pipelineStage = PipelineStage.COMPLETED_TTS
        }
        shouldContinueConversation = false
        pipelineRunning.complete(endReason)
    }

    /**
     * Whether the follow-up window may open after this pipeline: its reply was a spoken answer
     * that played to the end (see [FollowUpPolicy.replyQualifies]). Read once it has ended.
     */
    fun replyQualifiesForFollowUp(): Boolean = FollowUpPolicy.replyQualifies(
        answersARequest = pipelineStartMode == PipelineStartMode.WAKE_WORD_DETECTED ||
            pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION,
        playedToEnd = replyPlayedToEnd,
        stoppedEarly = stoppedEarly,
        replyMs = if (replyBytesPerMs > 0) replyBytes / replyBytesPerMs else 0L,
        replyPeak = replyPeak,
        replyText = replyText,
    )

    suspend fun processAudioPipelineMessage(packet: WyomingPacket) {
        if (captureTurn?.aborted == true) return
        when (packet.type) {
            WyomingEvent.TRANSCRIBE -> handleTranscribe()
            WyomingEvent.VOICE_STARTED -> handleVoiceStarted()
            WyomingEvent.VOICE_STOPPED -> handleVoiceStopped()
            WyomingEvent.TRANSCRIPT -> handleTranscript(packet)
            WyomingEvent.HANDLED -> handleHandled(packet)
            WyomingEvent.SYNTHESIZE -> handleSynthesize(packet)
            WyomingEvent.AUDIO_START, WyomingEvent.AUDIO_CHUNK, WyomingEvent.AUDIO_STOP -> {
                // Timed as it arrives, before the queue, so the queue's own wait is counted too.
                timeReplyAudio(packet)
                queueAudioMessage(packet)
            }

            WyomingEvent.PIPELINE_ENDED -> handlePipelineEnded()
            WyomingEvent.ERROR -> handlePipelineError(packet)
        }
    }

    private fun timeReplyAudio(packet: WyomingPacket) {
        when (packet.type) {
            WyomingEvent.AUDIO_START -> replyTiming.onAudioStart(
                packet.getProp("rate").toIntOrNull() ?: 0,
                packet.getProp("width").toIntOrNull() ?: 0,
                packet.getProp("channels").toIntOrNull() ?: 0,
            )
            WyomingEvent.AUDIO_CHUNK -> replyTiming.onChunkReceived(packet.payload.size)
            WyomingEvent.AUDIO_STOP -> replyTiming.onAudioStop()?.let { Timber.i(it) }
        }
    }

    private suspend fun queueAudioMessage(packet: WyomingPacket) {
        audioInMessageQueue.send(packet)
    }

    private suspend fun audioInMessageHandler() {
        val job = scope.launch(Dispatchers.Default) {
            Timber.d("AudioIn message handler started.")
            try {
                while (true) {
                    val msg = audioInMessageQueue.receive()
                    when (msg.type) {
                        WyomingEvent.AUDIO_START -> handleAudioStart(msg)
                        WyomingEvent.AUDIO_CHUNK -> handleAudioChunk(msg)
                        WyomingEvent.AUDIO_STOP -> handleAudioStop()
                    }
                    yield()
                }
            } finally {
                withContext(NonCancellable) {
                    Timber.d("Ending AudioIn message handler.")
                    audioInMessageQueue.cancel()
                }
            }
        }
        result = pipelineRunning.await()
        job.cancel()
        Timber.d("Audio message handler stopped.")

    }

    internal fun handleTranscribe() {
        pipelineStage = PipelineStage.LISTENING
    }

    internal fun handleVoiceStarted() {
        pipelineStage = PipelineStage.VOICE_STARTED
    }

    internal fun handleVoiceStopped() {
        replyTiming.onSpeechEnded()
        pipelineStage = PipelineStage.VOICE_STOPPED
    }

    internal fun handleTranscript(packet: WyomingPacket) {
        val text = packet.getProp("text")
        lastRequestTranscript = text
        onRequestTranscript(pipelineId, text)
        // Handle pipeline cancel words
        if (isContinuation && text.lowercase().replace(".", "") in CONTINUATION_STOP_WORDS) {
            stop()
            return
        }
        pipelineStage = PipelineStage.AWAITING_RESPONSE
    }

    internal fun handleHandled(packet: WyomingPacket) {
        if (shouldContinueConversation) return

        if (packet.getProp("context") != "") {
            val context = json.parseToJsonElement(packet.getProp("context")).jsonObject
            val intentOutput = context["intent_output"]?.jsonObject
            if (intentOutput != null) {
                shouldContinueConversation = intentOutput["continue_conversation"]?.jsonPrimitive?.boolean ?: false
            }
            Timber.d("Continue conversation: $shouldContinueConversation")
        }
    }

    internal fun handleSynthesize(packet: WyomingPacket) {
        val text = packet.getProp("text")
        replyText = (replyText ?: "") + text
        if (text.isNotEmpty()) {
            onResponseTranscript(pipelineId, text)
        }
        if (pipelineStage != PipelineStage.STREAMING_TTS) {
            pipelineStage = PipelineStage.AWAITING_TTS
        }
    }

    internal suspend fun handleAudioStart(msg: WyomingPacket) {
        val rate = msg.getProp("rate").toInt()
        val width = msg.getProp("width").toInt()
        val channels = msg.getProp("channels").toInt()
        replyBytesPerMs = rate * width * channels / 1000
        overlap = if (pipelineStartMode == PipelineStartMode.WAKE_WORD_DETECTED ||
            pipelineStartMode == PipelineStartMode.CONTINUE_CONVERSATION) {
            ReplyOverlap(rate, width, channels)
        } else null
        if (isReplySilent()) {
            // Nothing to play: the stages still move on as usual, so the pipeline ends normally.
            pipelineStage = PipelineStage.STARTING_TTS
            return
        }
        try {
            withTimeout(1.seconds) {
                // Polled often: every wait here delays the start of the reply.
                while (!mediaManager.voicePlayer.isRunning()) {
                    delay(10.milliseconds)
                }
            }
            withTimeout(1.seconds) {
                mediaManager.voicePlayer.play(rate, width, channels, pipelineId)
                while (!mediaManager.voicePlayer.isReady()) {
                    delay(10.milliseconds)
                }
            }
        } catch (_: Exception) {
            return
        }
        pipelineStage = PipelineStage.STARTING_TTS
    }

    internal fun handleAudioChunk(event: WyomingPacket) {
        if (pipelineStage == PipelineStage.STARTING_TTS) pipelineStage = PipelineStage.STREAMING_TTS
        // A silent reply's audio is dropped. Nothing counts as played, so no follow-up window opens.
        if (replySilent == true) return

        if (mediaManager.voicePlayer.isReady() && pipelineStage == PipelineStage.STREAMING_TTS) {
            try {
                // Timed as the audio is handed over; logged after, so the log does not delay it.
                val firstAudio = replyTiming.onAudioWritten()
                val dip = overlap
                if (dip == null || !config.bargeIn || !config.echoCancellation || config.isMuted) {
                    dip?.mix(event.payload, 0L, false) { false }
                    mediaManager.voicePlayer.writeData(event.payload)
                } else {
                    dip.slices(event.payload) { block ->
                        if (pipelineStage != PipelineStage.STREAMING_TTS || !mediaManager.voicePlayer.isReady()) {
                            false
                        } else {
                            val pcm = dip.mix(block, android.os.SystemClock.elapsedRealtime(),
                                config.bargeIn && config.echoCancellation && !config.isMuted,
                                earlyReplyEvidence(), ::nearbyDuringReply)
                            mediaManager.voicePlayer.writeData(pcm)
                            true
                        }
                    }
                }
                firstAudio?.let { Timber.i(it) }
                replyBytes += event.payload.size
                // Only until it is clearly not silent; no need to look at every sample after that.
                if (replyPeak < FollowUpPolicy.SILENT_PEAK) {
                    replyPeak = maxOf(replyPeak, FollowUpPolicy.peak16(event.payload))
                }
            } catch (_: Exception) {
                Timber.e("Error writing audio data")
            }
        }
    }

    internal fun handleAudioStop() {
        scope.launch {
            try {
                if (pipelineStage == PipelineStage.STREAMING_TTS && mediaManager.voicePlayer.isPlaying()) {
                    // We send 'played' but we DON'T stop immediately, to allow draining.
                    // The next synthesizer or a reset will stop it properly.
                    mediaManager.voicePlayer.flush()
                    withTimeout(1.seconds) {
                        while (mediaManager.voicePlayer.isPlaying()) {
                            delay(100.milliseconds)
                        }
                    }
                }
                // Force stop audio as something is wrong
                mediaManager.voicePlayer.forceStop()
            } catch (_: Exception) {
                Timber.d("Audio stop timed out")
            } finally {
                withContext(NonCancellable) {
                    if (!stoppedEarly && replyBytes > 0) replyPlayedToEnd = true
                    sendPlayedOnce()
                    pipelineStage = PipelineStage.COMPLETED_TTS
                    handlePipelineEnded()
                }
            }
        }
    }

    internal fun handlePipelineEnded() {
        if (pipelineStage == PipelineStage.AWAITING_TTS || pipelineStage == PipelineStage.STREAMING_TTS) {
            Timber.d("Pipeline ended but TTS is in stage $pipelineStage. Waiting for TTS audio to complete")
        } else {
            pipelineRunning.complete(PipelineEndReason.END_OF_PIPELINE)
        }
    }


    internal fun handlePipelineError(event: WyomingPacket) {
        val code = event.getProp("code")
        val text = event.getProp("text")

        onErrorMessage(pipelineId, text)

        val isDuplicateWakeUp = code == "duplicate_wake_up_detected"

        if (isDuplicateWakeUp) {
            Timber.d("Speech-to-text cancelled to avoid duplicate wake-up. Handled gracefully.")
            pipelineRunning.complete(PipelineEndReason.DUPLICATE_WAKEUP)
            return
        }

        // Nothing said: after a follow-up, someone or something made a noise; after a wake word,
        // it was likely a false wake. Either way nobody asked anything, so no error sound.
        if (code in NO_SPEECH_ERROR_CODES && (isFollowUp || config.quietWhenNothingSaid)) {
            Timber.i("${if (isFollowUp) "FollowUp" else "Pipeline"}: Home Assistant heard no words ($code), ending quietly")
            shouldContinueConversation = false
            sendMessage(buildAudioStopMessage())
            pipelineRunning.complete(PipelineEndReason.NO_SPEECH)
            return
        }

        val toastMessage = text.ifEmpty { "Error: $code" }
        config.eventBroadcaster.notifyEvent(Event("recognitionError", toastMessage, code))
        shouldContinueConversation = false

        sendMessage(buildAudioStopMessage())
        pipelineRunning.complete(PipelineEndReason.ERRORED)
    }


    /**
     * Notifies of wake word detection.
     */
    internal fun buildDetectionMessage(): WyomingPacket {
        val detectionPacket = WyomingPacket(
            "detection",
            buildJsonObject {
                put("name", if (separateWakeUp) "${config.wakeWord} (${config.uuid.take(8)})" else config.wakeWord)
                put("timestamp", isoNow())
                put("speaker", "")
            },
        )
        return detectionPacket
    }

    /**
     * Initiates a pipeline run.
     */
    internal fun buildRunPipelineMessage(startStage: PipelineStartMode): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.RUN_PIPELINE,
            buildJsonObject {
                put("name", "VACA ${config.uuid}")
                put("start_stage", if (startStage == PipelineStartMode.WAKE_WORD_DETECTED || startStage == PipelineStartMode.CONTINUE_CONVERSATION) "asr" else "tts")
                put("end_stage", "tts")
                put("restart_on_end", false)
                if (startStage == PipelineStartMode.WAKE_WORD_DETECTED && wakeWordAudioMs > 0) {
                    put("wake_word_audio_ms", wakeWordAudioMs)
                }
                putJsonObject("snd_format") {
                    put("rate", config.sampleRate)
                    put("width", config.audioWidth)
                    put("channels", config.audioChannels)
                }
            }
        )
        return packet
    }

    internal fun buildAudioPacketMessage(audio: ByteArray): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.AUDIO_CHUNK,
            buildJsonObject {
                put("rate", config.sampleRate)
                put("width", config.audioWidth)
                put("channels", config.audioChannels)
            },
            audio
        )
        return packet
    }

    internal fun buildAudioStopMessage(): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.AUDIO_STOP,
            buildJsonObject { put("timestamp", isoNow()) },
            ByteArray(0),
        )
        return packet
    }

    private fun sendPlayedOnce() {
        if (playedSent.compareAndSet(false, true)) sendMessage(buildPlayedMessage())
    }

    internal fun buildPlayedMessage(): WyomingPacket {
        val packet = WyomingPacket(
            WyomingEvent.PLAYED,
            buildJsonObject {},
            ByteArray(0),
        )
        return packet
    }
}
