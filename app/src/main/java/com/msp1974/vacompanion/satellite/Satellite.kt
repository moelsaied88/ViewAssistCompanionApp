package com.msp1974.vacompanion.satellite

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.media3.common.Player
import androidx.core.net.toUri
import com.msp1974.vacompanion.audio.AudioDSP
import com.msp1974.vacompanion.audio.CaptureTurn
import com.msp1974.vacompanion.audio.ReplyEvidence
import com.msp1974.vacompanion.audio.AudioOutputRouter
import com.msp1974.vacompanion.audio.DetectionBuffer
import com.msp1974.vacompanion.audio.LocalWakeDuck
import com.msp1974.vacompanion.audio.WakeDuckPolicy
import com.msp1974.vacompanion.audio.MicLevelMonitor
import com.msp1974.vacompanion.audio.WakeMicLevel
import com.msp1974.vacompanion.audio.MicrophoneAudioStream
import com.msp1974.vacompanion.audio.PreRollRing
import com.msp1974.vacompanion.audio.SpeechOnsetDetector
import com.msp1974.vacompanion.broadcasts.BroadcastSender
import com.msp1974.vacompanion.broadcasts.VacaUdpBroadcast
import com.msp1974.vacompanion.data.AvailableAlarms
import com.msp1974.vacompanion.data.AvailableWakeSounds
import com.msp1974.vacompanion.players.MusicPlayerService
import com.msp1974.vacompanion.device.camera.CameraAvailability
import com.msp1974.vacompanion.device.camera.MotionDetector
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.FacePresence
import com.msp1974.vacompanion.device.ReplyVolume
import com.msp1974.vacompanion.device.WakeVoice
import com.msp1974.vacompanion.device.VolumeObserver
import com.msp1974.vacompanion.ui.DiagnosticInfo
import com.msp1974.vacompanion.audio.AudioInRouter
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.FirebaseManager
import com.msp1974.vacompanion.utils.Helpers
import com.msp1974.vacompanion.utils.LogcatReader
import com.msp1974.vacompanion.wakeword.AvailableWakeWords
import com.msp1974.vacompanion.utils.EventListener
import com.msp1974.vacompanion.utils.CustomFileDownloader
import com.msp1974.vacompanion.utils.Helpers.Companion.capitalizeWords
import com.msp1974.vacompanion.utils.SoundControl.Companion.isDoNotDisturbEnabled
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider
import com.msp1974.vacompanion.wyoming.EVENT_TYPE
import com.msp1974.vacompanion.wyoming.SatelliteState
import com.msp1974.vacompanion.wyoming.WyomingCapabilitiesBuilder
import com.msp1974.vacompanion.wyoming.WyomingClientHandler
import com.msp1974.vacompanion.wyoming.WyomingCustomEventType
import com.msp1974.vacompanion.wyoming.WyomingEvent
import com.msp1974.vacompanion.wyoming.WyomingInfoBuilder
import com.msp1974.vacompanion.wyoming.WyomingPacket
import io.github.z4kn4fein.semver.toVersion
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.floatOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import timber.log.Timber
import java.time.Instant
import java.time.format.DateTimeFormatter
import java.util.Date
import kotlin.concurrent.atomics.ExperimentalAtomicApi
import kotlin.text.ifEmpty
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

interface ISatelliteEvent {
    fun onEvent(event: String, data: JsonObject)
    fun sendSatelliteMessage(clientId: String, type: String, data: JsonObject, payload: ByteArray = ByteArray(0))
}

enum class AudioRouteOption { NONE, DETECT, STREAM}


abstract class Satellite(var context: Context, val deviceManager: DeviceManager, val scope: CoroutineScope, clientIdString: String): ISatelliteEvent, EventListener {

    val config = deviceManager.config
    val deviceInfo = deviceManager.deviceInfo

    private val chimeGeneration = java.util.concurrent.atomic.AtomicLong()
    @Volatile var clientId = clientIdString
        set(value) {
            if (field != value) chimeGeneration.incrementAndGet()
            field = value
        }
    val mediaManager: SatelliteMediaManager = SatelliteMediaManager(context, config)

    var sensorJob: Job? = null
    var motionTask: MotionDetector? = null

    private val customFilesHandler = SatelliteCustomFilesHandler(context, deviceManager)

    private val eventHandler = SatelliteCustomEventHandler(context, deviceManager, scope, this)

    private val firebase = FirebaseManager.getInstance(context)

    @Volatile private var wakeWordHandler: SatelliteWakeWorkHandler? = null
    @Volatile private var audioPipeline: SatelliteAudioPipeline? = null
    private var audioPipelineLastStateChange = System.currentTimeMillis()

    // Tells the screen when this device is listening to the user - after the wake word, and for
    // a follow-up question without it - so it can show the listening glow.
    private val listeningIndicator = ListeningIndicator { listening ->
        config.eventBroadcaster.notifyEvent(Event(EVENT_ASSIST_LISTENING, !listening, listening))
    }

    // Consecutive automatic restarts attempted after the wake word engine failed on its own
    // (see onEngineFailure below). Reset once the engine reports RUNNING again, so a transient
    // fault gets a fresh budget next time rather than exhausting it permanently.
    private var wakeWordEngineRestartAttempts = 0
    // Start/stop/restart of wake word detection must not overlap: a settings push can change several
    // wake word settings at once, each asking for a restart, and overlapping restarts leave an
    // orphaned engine running that reports every wake word a second time.
    private val wakeWordLock = Mutex()

    // The only owner of the microphone. The wake word engine and any listening audio pipeline
    // subscribe to it; it is open only while at least one of them is.
    private val microphone = MicrophoneAudioStream(context, deviceManager, scope) {
        audioPipeline?.isListening == true
    }.apply {
        replyTurn = { activeReplyId() }
        onRecorderLost = { next -> audioPipeline?.captureTurn?.lost(next) }
    }

    protected abstract fun pipelineClient(id: String): WyomingClientHandler?

    private fun activeReplyId(): Long? {
        val current = audioPipeline ?: return null
        if (current.pipelineStage != PipelineStage.STREAMING_TTS ||
            (current.pipelineStartMode != PipelineStartMode.WAKE_WORD_DETECTED &&
                current.pipelineStartMode != PipelineStartMode.CONTINUE_CONVERSATION) ||
            !config.bargeIn || config.isMuted || !config.echoCancellation ||
            config.wakeLevelCalibration.isActive || mediaManager.alarmPlayer.isSounding() ||
            !mediaManager.voicePlayer.isPlaying()) return null
        return current.pipelineId
    }

    // The last moments of audio, kept while the wake word engine listens, so the wake word itself
    // can be sent to Home Assistant when the setting is on.
    private val preRoll = PreRollRing(microphone, scope)

    /** Keeps the pre-roll running exactly when the engine listens and the setting asks for it. */
    @Synchronized private fun syncPreRoll() {
        val handler = wakeWordHandler
        if (config.sendWakeWordAudio && handler?.listensForWake == true) {
            preRoll.setMuted(config.isMuted || handler.muted)
            preRoll.start()
        } else {
            preRoll.stop()
        }
    }

    private var soundEffectFinishTime: Long = 0
    private var currentWakeWordSoundUri: android.net.Uri? = null

    private var _satelliteState = MutableStateFlow(SatelliteState.STOPPED)
    val satelliteState: StateFlow<SatelliteState> = _satelliteState.asStateFlow()

    // WyomingServerStatus.satelliteRunning (derived from this via WyomingTCPServer.updateStatus)
    // is the single source of truth for "is the satellite running" app-wide - see VAViewModel.State.satelliteRunning.
    var state: SatelliteState = SatelliteState.STOPPED
        set(value) {
            field = value
            _satelliteState.value = value
        }
    private var volumeObserver: VolumeObserver? = null

    private var lastAudioLevel = 0f
    private var lastDetectionLevel = 0f

    @Volatile private var playbackMuted = false
    private val audioLogManager: SatelliteAudioLog = SatelliteAudioLog(config).apply {
        onPlaybackStatusChanged = { playing ->
            playbackMuted = playing
            muteMicrophone(config.isMuted)
            sendDiagnostics(lastAudioLevel, lastDetectionLevel)
        }
    }

    suspend fun start() {
        // Add config change listeners
        Timber.d("Satellite starting...")
        val startTime = System.currentTimeMillis()

        state = SatelliteState.STARTING
        config.eventBroadcaster.addListener(this)

        val loadedSettings = waitForSettings()
        if (!loadedSettings) {
            // Try 1 more time in case of timing issue
            sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
            })
            if (!waitForSettings(5000)) {
                state = SatelliteState.ERROR
                return
            }
        }

        // Verify app version
        if (!validateAppVersion()) {
            BroadcastSender.sendBroadcast(context, BroadcastSender.VERSION_MISMATCH)
            state = SatelliteState.STOPPED
            return
        }

        customFilesLoader()

        // Before the observer is registered so it cannot read half-applied volumes back into config
        eventHandler.applyVolumes()

        volumeObserver =VolumeObserver(context) { musicVolume, notificationVolume, alarmVolume ->
            if (config.musicVolume != musicVolume) {
                config.musicVolume = musicVolume
                sendSetting("music_volume", musicVolume)
            }

            if (config.notificationVolume != notificationVolume) {
                config.notificationVolume = notificationVolume
                sendSetting("notification_volume", notificationVolume)
            }

            if (config.alarmVolume != alarmVolume) {
                config.alarmVolume = alarmVolume
                sendSetting("alarm_volume", alarmVolume)
            }
        }
        volumeObserver?.register()

        scope.launch {
            warmUpAudioResources()
            startSensorMonitor()
            startWakeWordDetection()
            eventHandler.run()
        }

        sendDeviceStates()

        Timber.d("Satellite started in ${System.currentTimeMillis() - startTime}ms")

        state = SatelliteState.RUNNING
        sendPendingSettings()
        BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_STARTED)

        audioManager.registerAudioDeviceCallback(audioDeviceCallback, null)
        AudioInRouter.addActiveMicInputListener(activeMicInputListener)
    }

    // HA lists the audio inputs and outputs from the capabilities, so tell it when they change.
    // Device events arrive in bursts (and once on registration for everything already present),
    // so they are debounced and only a real change in the lists is sent.
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val audioDeviceHandler = Handler(Looper.getMainLooper())
    private val audioDevicesChanged = Runnable {
        scope.launch {
            if (state == SatelliteState.RUNNING) {
                if (deviceInfo.refreshAudioDevices()) {
                    Timber.d("Audio devices changed - sending capabilities")
                    sendCapabilities()
                }
                // Connecting or removing a device can move the active input/output.
                sendAudioSettingsIfChanged()
            }
        }
    }

    // The ids of the input and output in use (AudioDeviceInfo ids, as listed in the
    // capabilities), so HA can match them to that list. -1 means none could be determined.
    private fun buildAudioSettings() = buildJsonObject {
        put("audio_input", AudioInRouter.activeMicInputId)
        put("audio_output", AudioOutputRouter.activeOutputId(context, config))
    }

    private var lastAudioSettings: JsonObject? = null

    private fun sendAudioSettingsIfChanged(force: Boolean = false) {
        val audio = buildAudioSettings()
        if (!force && audio == lastAudioSettings) return
        lastAudioSettings = audio
        sendCustomEvent(WyomingCustomEventType.SETTINGS, buildJsonObject {
            put("timestamp", isoNow())
            put("settings", audio)
        })
    }

    private val activeMicInputListener: () -> Unit = {
        if (state == SatelliteState.RUNNING) sendAudioSettingsIfChanged()
    }
    private val audioDeviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) = scheduleAudioDeviceCheck()
        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) = scheduleAudioDeviceCheck()
    }

    private fun scheduleAudioDeviceCheck() {
        audioDeviceHandler.removeCallbacks(audioDevicesChanged)
        audioDeviceHandler.postDelayed(audioDevicesChanged, AUDIO_DEVICE_DEBOUNCE_MS)
    }


    suspend fun waitForSettings(waitTime: Long = 10000): Boolean {
        try {
            withTimeout(waitTime.milliseconds) {
                // Wait for settings to be processed
                while (!config.initSettings) {
                    delay(100.milliseconds)
                }
                Timber.d("Initial settings downloaded")
            }
            return true
        } catch (e: Exception) {
            Timber.e("Error waiting for settings: ${e.message.toString()}")
            return false
        }
    }

    suspend fun customFilesLoader() {
        // Refresh available sounds and alarms first so they are available for preloading
        config.availableWakeSounds = AvailableWakeSounds(context, deviceManager).get()
        config.availableAlarms = AvailableAlarms(context, deviceManager).get()

        // Look for custom files
        if (config.customFiles.toString() != "") {
            val result = customFilesHandler.downloadAllCustomFiles()
            if (result) {
                config.availableWakeWords = AvailableWakeWords(context).get()
                // Refresh again after download to include new files
                config.availableWakeSounds = AvailableWakeSounds(context, deviceManager).get()
                config.availableAlarms = AvailableAlarms(context, deviceManager).get()

                val infoBuilder = WyomingInfoBuilder(deviceManager)
                sendEvent(WyomingEvent.INFO, infoBuilder.buildInfo())

                sendCapabilities()
            }
        }
    }

    fun sendDeviceStates() {
        // TODO: Do not put screen state in here as conflicts with update in MainActivity on satellite start
        sendStatus(
            buildJsonObject {
                putJsonObject("sensors") {
                    put("do_not_disturb", isDoNotDisturbEnabled(context))
                    put("motion_detected", false)
                }
                putJsonObject("media_player") {
                    put("playing", false)
                }
            }
        )
        sendAudioSettingsIfChanged(force = true)
    }

    fun prepareSatelliteTakeover(clientId: String) {
        AttendedWake.stop()
        // This must run before WyomingTCPServer resumes reading the new connection.
        // Otherwise its settings event can arrive before initSettings is reset.
        this.clientId = clientId
        config.initSettings = false
    }

    suspend fun handleSatelliteTakeover(clientId: String) {
        if (this.clientId != clientId) return

        val loadedSettings = waitForSettings(5000)
        if (!loadedSettings) {
            if (this.clientId != clientId) return

            // Explicitly request settings from the reconnected client
            sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
            })
            if (!waitForSettings(5000)) {
                if (this.clientId != clientId) return

                // Connection is live; continue with cached settings rather than
                // wedging the satellite into ERROR just because the refresh was slow.
                Timber.w("Settings not received after reconnect; continuing with cached settings")
            }
        }

        if (this.clientId != clientId) return

        // Verify app version
        if (!validateAppVersion()) {
            stop()
            start()
        } else {
            BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_CLIENT_UPDATED)
        }
    }

    suspend fun stop() {
        state = SatelliteState.STOPPING
        config.initSettings = false
        config.eventBroadcaster.removeListener(this)
        audioManager.unregisterAudioDeviceCallback(audioDeviceCallback)
        AudioInRouter.removeActiveMicInputListener(activeMicInputListener)
        audioDeviceHandler.removeCallbacks(audioDevicesChanged)

        stopAudioPipeline()
        listeningIndicator.clear()
        LocalWakeDuck.release(config)

        mediaManager.stopAll()

        volumeObserver?.unregister()

        scope.launch {
            eventHandler.stop()
            stopWakeWordDetection()
            stopMotionDetection()
        }.join()

        stopSensors()
        state = SatelliteState.STOPPED
        BroadcastSender.sendBroadcast(context, BroadcastSender.SATELLITE_STOPPED)
    }

    fun validateAppVersion(): Boolean {
        // Verify app version
        // Compare the release number only, so a test build such as 0.14.1-mictest counts as 0.14.1.
        val appVersion = deviceInfo.software.appVersion.substringBefore("-")
        if (appVersion.toVersion() < config.minRequiredApkVersion.toVersion() ) {
            Timber.w("Does not meet min app version requirement. Version: ${deviceInfo.software.appVersion}, Min: ${config.minRequiredApkVersion} ")
            return false
        }
        return true
    }

    suspend fun processMessage(packet: WyomingPacket) {
        when (packet.type) {
            WyomingEvent.CUSTOM_EVENT -> customEventHandler(clientId, packet)
            else -> {
                try {
                    if (audioPipeline != null && audioPipeline?.pipelineStage != PipelineStage.ENDED) {
                        audioPipeline?.processAudioPipelineMessage(packet)
                    } else if (packet.type == "audio-start") {
                        handleAudioStart(packet)
                    } else if (packet.type == "transcribe") {
                        handleTranscribe(packet)
                    }
                } catch (e: Exception) {
                    Timber.e("Error processing message: ${e.message.toString()}")
                }
            }
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    suspend fun startWakeWordDetection() = wakeWordLock.withLock { startWakeWordDetectionLocked() }

    private suspend fun startWakeWordDetectionLocked() {
        if (wakeWordHandler != null) {
            wakeWordHandler?.stop()
            wakeWordHandler = null
        }

        Timber.i(
            "Experimental settings: wake word arbitration=${config.wakeWordArbitrationEnabled}, " +
                "ducking scope=${config.duckScope}, " +
                "suppress wake sound=${config.suppressWakeSound}, echo cancellation=${config.echoCancellation} (${config.echoCanceller}), " +
                "interrupt with wake word=${config.bargeIn} (margin ${"%.2f".format(config.bargeInMargin)}), both microphones=${config.useBothMics}, minimum mic level=${config.micMinLevel} dB, level calibration=${"%+.1f".format(config.wakeLevelOffsetDb)} dB, " +
                "wave to stop=${config.waveToStop} (${config.waveSensitivity}), " +
                "look to talk=${config.lookToTalk} (threshold ${"%.2f".format(config.lookToTalkThreshold)}), " +
                "wake on approach=${config.wakeOnApproach}, " +
                "reply volume by distance=${config.replyVolumeByDistance} (range ${config.replyVolumeRange}%), " +
                "follow-up window=${config.followUpSeconds}s"
        )
        Timber.d("Starting Wake Word Detection")
        sendDiagnostics(0f, 0f)
        withContext(Dispatchers.Default) {
            val handler = object : SatelliteWakeWorkHandler(context, deviceManager, scope, microphone) {
                override fun onStateChange(state: WakeWordHandlerState) {
                    Timber.d("Wake word handler state: $state")
                    if (state == WakeWordHandlerState.RUNNING) {
                        wakeWordEngineRestartAttempts = 0
                    }
                }

                override fun onEngineFailure(error: Throwable) {
                    scope.launch { handleWakeWordEngineFailure(error) }
                }

                override suspend fun onAudio(audio: WakeWordEngineProvider.AudioResult.Audio) {
                    audioLogManager.onAudio(audio.audio)
                }

                override suspend fun onWakeWordDetected(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession) {
                    if (!session.isCurrent()) return
                    if (detection.replyTurn != null && verifiedReplyId() != detection.replyTurn) return
                    Timber.d("Wake word detected: $detection")
                    if (detection.cueMark != null) {
                        // A cued question can never stop a reply, alarm or announcement.
                        if (canVerifyPlayback()) handleWakeWordDetection(detection, session = session)
                        return
                    }
                    if (config.bargeIn && isSpeakingReply()) {
                        bargeIn(detection, session)
                    } else if (isResponding()) {
                        interruptResponse(detection, session)
                    } else if (mediaManager.alarmPlayer.isSounding()) {
                        onStopWordDetected(detection, session)
                    } else {
                        handleWakeWordDetection(detection, session = session)
                    }
                }

                override suspend fun onNearMiss(detection: WakeWordEngineProvider.WakeWordDetection, levelDb: Float?, session: WakeSession) {
                    if (!session.isCurrent()) return
                    val broadcast = VacaUdpBroadcast.instance ?: return
                    if (levelDb == null || config.isMuted || isResponding() || arbitratingWakeWord || audioPipeline != null) return
                    val lift = WakePreview.clarity(microphone.level.wakeLevels(), microphone.outputLevel.wakeLevels())
                    scope.launch { answerNearMiss(broadcast, detection, levelDb, lift, session) }
                }

                override fun verifiedReplyId(): Long? =
                    if (config.sendWakeWordAudio && preRoll.isRunning && !arbitratingWakeWord &&
                        clientId.isNotEmpty()) activeReplyId() else null

                override fun canVerifyPlayback(): Boolean =
                    config.sendWakeWordAudio && preRoll.isRunning && closeTalkAllowed()

                override fun closeTalkAllowed(): Boolean =
                    !config.isMuted && !isResponding() && !arbitratingWakeWord && audioPipeline == null &&
                        !mediaManager.alarmPlayer.isSounding()

                override suspend fun onStopWordDetected(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession) {
                    if (!session.isCurrent()) return
                    Timber.d("Stop word detected: $detection")
                    handleStopWord()
                }

                override fun onDiagnostics(level: Float, lastDetectionLevel: Float) {
                    sendDiagnostics(level, lastDetectionLevel)
                }

                override fun bargeInMargin(): Float? =
                    if (config.bargeIn && isSpeakingReply()) config.bargeInMargin else null

            }
            synchronized(this@Satellite) {
                wakeWordHandler = handler
                microphone.setMuted(config.isMuted)
                handler.setMuted(config.isMuted || playbackMuted)
            }
            handler.run()
        }
        syncPreRoll()
    }

    suspend fun stopWakeWordDetection() = wakeWordLock.withLock { stopWakeWordDetectionLocked() }

    private suspend fun stopWakeWordDetectionLocked() {
        AttendedWake.stop()
        preRoll.stop()
        wakeWordHandler?.stop()
        wakeWordHandler = null
    }


    suspend fun restartWakeWordDetection() = wakeWordLock.withLock {
        stopWakeWordDetectionLocked()
        warmUpAudioResources()
        startWakeWordDetectionLocked()
    }

    // Reacts to SatelliteWakeWorkHandler.onEngineFailure - the wake word engine's audio/
    // detection loop ending on its own rather than via a deliberate stop(). Previously nothing
    // restarted it in this case, leaving wake-word capture permanently dead until the app was
    // restarted (see issue #65). Bounded with a short backoff so a persistently broken engine
    // (e.g. a corrupt custom model) doesn't spin in a tight restart loop.
    private suspend fun handleWakeWordEngineFailure(error: Throwable) {
        if (wakeWordEngineRestartAttempts >= MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS) {
            Timber.e("Wake word engine failed $wakeWordEngineRestartAttempts times in a row, giving up automatic restart: ${error.message}")
            firebase.logEvent(FirebaseManager.WAKE_WORD_ENGINE_RESTART_GIVEN_UP, mapOf("engine" to config.wakeWordEngine))
            return
        }
        wakeWordEngineRestartAttempts++
        Timber.w("Restarting wake word engine after unexpected failure (attempt $wakeWordEngineRestartAttempts/$MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS): ${error.message}")
        firebase.logEvent(
            FirebaseManager.WAKE_WORD_ENGINE_RESTART,
            mapOf("engine" to config.wakeWordEngine, "attempt" to wakeWordEngineRestartAttempts.toString())
        )
        delay(WAKE_WORD_ENGINE_RESTART_DELAY_MS.milliseconds)
        restartWakeWordDetection()
    }

    @Volatile private var arbitratingWakeWord = false

    // True while barge-in replaces the reply's pipeline with a new one: the old one's end then
    // leaves the ducking (this device's and the group's) in place for the new request.
    @Volatile private var bargingIn = false

    // Audio kept from the moment a wake word was heard until this device knows whether it answers.
    @Volatile private var detectionBuffer: DetectionBuffer? = null

    // The follow-up window's audio once it is feeding a follow-up request's pipeline (see
    // openFollowUpWindow). Dropped like the wake word's kept audio.
    @Volatile private var followUpMinimum = SpeechOnsetDetector.MIN_LEVEL_DBFS
    @Volatile private var followUpFeed: FollowUpWindow? = null

    // The follow-up window while it listens for speech, and how many follow-ups (requests without
    // the wake word) have been made since the wake word was last heard.
    @Volatile private var followUpWindowJob: FollowUpWindowJob? = null
    @Volatile private var followUpsInChain = 0

    private class FollowUpWindowJob(val job: Job) {
        // Something else took over (a wake word, an announcement): it sees to the ducking.
        @Volatile var replaced = false
    }

    private fun cancelDetectionBuffer() {
        detectionBuffer?.cancel()
        detectionBuffer = null
        followUpFeed?.cancel()
        followUpFeed = null
    }

    /** True while a pipeline is genuinely in progress: started, and neither ended nor stuck. */
    fun isResponding(): Boolean {
        val pipeline = audioPipeline ?: return false
        if (pipeline.pipelineStage == PipelineStage.ENDED) return false
        // One that has sat in a stage far too long is stuck, not responding, so a new wake word
        // may replace it.
        val stage = pipeline.pipelineStage.ordinal
        val ageSeconds = ((System.currentTimeMillis() - audioPipelineLastStateChange) / 1000).toInt()
        if (stage <= PipelineStage.AWAITING_RESPONSE.ordinal && ageSeconds > 15) return false
        if (stage <= PipelineStage.STREAMING_TTS.ordinal && ageSeconds > 30) return false
        return true
    }

    /**
     * A wake word heard while responding is an interruption: stop, and nothing more. The other
     * devices that heard it are told (this one wins unless another heard it much louder, so usually
     * none of them answers), but this device doesn't wait to be told.
     */
    private suspend fun interruptResponse(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession) {
        Timber.i("Wake word heard while responding, interrupting")
        val level = MicLevelMonitor.calibrated(
            microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb
        )
        if (!session.isCurrent()) return
        VacaUdpBroadcast.instance?.reportInterruption(detection.score, level)
        if (!session.isCurrent()) return
        cancelDetectionBuffer()
        audioPipeline?.stop()
        audioPipeline = null
        if (mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
        }
    }

    /**
     * The wake word score came close to the threshold here without reaching it. If another device
     * heard the wake word and this one was clearly the loudest (the speaker is next to it), this one
     * answers instead. What is said from now on is kept meanwhile, as for a detection, but there is
     * no sound and nothing ducks unless it wins.
     */
    private suspend fun answerNearMiss(
        broadcast: VacaUdpBroadcast,
        detection: WakeWordEngineProvider.WakeWordDetection,
        levelDb: Float,
        clarity: Int?,
        session: WakeSession,
    ) {
        if (!session.isCurrent()) return
        syncPreRoll()
        val buffer = if (preRoll.isRunning) DetectionBuffer(preRoll) else DetectionBuffer(microphone.audio, scope)
        val won = try {
            session.isCurrent() && broadcast.reportNearMiss(detection.score, levelDb, clarity)
        } catch (e: Exception) {
            Timber.w("Near miss report failed: ${e.message}")
            false
        }
        if (!won || !session.isCurrent() || config.isMuted || isResponding() || arbitratingWakeWord || audioPipeline != null) {
            buffer.cancel()
            return
        }
        Timber.i("Near miss: this device was clearly the loudest, answering")
        handleWakeWordDetection(detection, contest = false, kept = buffer, session = session)
    }

    /** True while the assistant's spoken reply (or an announcement) is playing on this device. */
    fun isSpeakingReply(): Boolean {
        val pipeline = audioPipeline ?: return false
        val stage = pipeline.pipelineStage
        if (stage == PipelineStage.ENDED) return false
        return stage == PipelineStage.STARTING_TTS || stage == PipelineStage.STREAMING_TTS ||
            mediaManager.voicePlayer.isPlaying()
    }

    /**
     * Barge-in ("Interrupt with wake word"): the wake word was heard while the reply was playing.
     * The reply stops at once and a new request starts, just as for a wake word heard while idle.
     *
     * Arbitration: this device reports that it is responding and, while its reply stops, waits for
     * the decision. A responding device wins unless another heard the wake word much louder (the
     * speaker is plainly at that one), so it then starts its new pipeline without contesting again,
     * or stays quiet if it lost.
     */
    private suspend fun bargeIn(detection: WakeWordEngineProvider.WakeWordDetection, session: WakeSession) {
        if (!session.isCurrent()) return
        Timber.i("BargeIn: wake word during reply, stopping playback (score=${detection.score})")
        val raw = microphone.level.wakeLevels()
        val clean = microphone.outputLevel.wakeLevels()
        val level = MicLevelMonitor.calibrated(
            WakePreview.vote(raw, clean, playing = true), config.wakeLevelOffsetDb
        )
        val decision = VacaUdpBroadcast.instance?.let { broadcast ->
            scope.async { session.isCurrent() && broadcast.arbitrateWakeWord(detection.score, level, responding = true) }
        }

        // Keep what is said from now on: the request follows the wake word straight away. Not yet
        // registered as detectionBuffer, as the old pipeline's teardown cancels that one.
        syncPreRoll()
        val buffer = if (preRoll.isRunning) DetectionBuffer(preRoll) else DetectionBuffer(microphone.audio, scope)

        if (!session.isCurrent()) {
            buffer.cancel()
            return
        }
        // Cut the speech now, rather than when the pipeline's teardown stops the player service.
        // The music stays down for the new request (a confirmed wake word only ducks it anew).
        if (WakeDuckPolicy.isConfirmedWake(detection.wakeWordId, detection.score, config.wakeWordThreshold)) {
            LocalWakeDuck.hold(config)
        } else {
            LocalWakeDuck.refresh(config)
        }
        bargingIn = true
        mediaManager.voicePlayer.forceStop()
        cancelDetectionBuffer()
        val old = audioPipeline
        old?.stop()

        // Start the new pipeline only once the old one has finished (so its unduck can't land
        // after the new one's duck, nor its teardown clear the new one) and the voice player
        // service has gone (the new pipeline starts its own), as continue conversation does.
        val settled = withTimeoutOrNull(BARGE_IN_SETTLE_MS.milliseconds) {
            old?.finished?.await()
            while (mediaManager.voicePlayer.isRunning()) delay(10.milliseconds)
        }
        if (settled == null) Timber.w("BargeIn: the reply took over ${BARGE_IN_SETTLE_MS} ms to stop, starting the new request anyway")
        if (audioPipeline === old) audioPipeline = null

        bargingIn = false

        if (session.isCurrent() && mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
        }
        if (decision?.await() == false || !session.isCurrent() || config.isMuted || clientId.isEmpty()) {
            Timber.i("BargeIn: lost arbitration, muted or disconnected, dropping buffered request")
            buffer.cancel()
            LocalWakeDuck.release(config)
            return
        }
        handleWakeWordDetection(detection, contest = false, kept = buffer, session = session)
    }

    suspend fun handleWakeWordDetection(
        detection: WakeWordEngineProvider.WakeWordDetection,
        // False: start without arbitrating (barge-in has already settled it).
        contest: Boolean = true,
        // Audio already being kept since the wake word (barge-in); a new buffer is made otherwise.
        kept: DetectionBuffer? = null,
        session: WakeSession? = null,
    ) {
        val captured = session?.generation ?: microphone.generation
        val generation = chimeGeneration.get()
        val mark = detection.cueMark
        val trialVote = if (mark != null) VacaUdpBroadcast.instance else null
        val trialOwner = if (mark != null) pipelineClient(clientId) else null
        fun current(): Boolean {
            if (!(session?.isCurrent() ?: (captured == microphone.generation))) return false
            if (mark == null) return true
            return contest && session != null && kept == null && trialOwner != null &&
                generation == chimeGeneration.get() && detection.wakeWordId == "hey_jarvis" &&
                trialVote != null && VacaUdpBroadcast.instance === trialVote &&
                pipelineClient(clientId) === trialOwner && audioPipeline == null &&
                !mediaManager.alarmPlayer.isSounding() && !isResponding() &&
                preRoll.isRunning && AttendedWake.current(config, mark, captured)
        }
        if (!current()) {
            kept?.cancel()
            return
        }
        if (clientId.isEmpty()) {
            Timber.e("Unable to run audio pipeline. Satellite not connected to HA")
            val toastMessage = "No connection to Home Assistant.  Unable to respond to voice command."
            BroadcastSender.sendBroadcast(context, BroadcastSender.TOAST_MESSAGE, toastMessage)
            kept?.cancel()
            return
        }
        soundEffectFinishTime = 0L

        // A spoken wake word never gets here while responding (it interrupts instead, see
        // onWakeWordDetected); a manual wake is simply ignored.
        if (isResponding() || arbitratingWakeWord) {
            kept?.cancel()
            return
        }
        arbitratingWakeWord = true

        var buffer: DetectionBuffer? = null
        var preview = false
        val voteStarted = SystemClock.elapsedRealtime()
        try {
            // Measured before the sound plays, so the device's own chime can't count towards it.
            val level = MicLevelMonitor.calibrated(
                microphone.level.peakDbfs(MicLevelMonitor.WAKE_WORD_WINDOW_MS), config.wakeLevelOffsetDb
            )
            // How loud the wake word reached the engine, for Home Assistant's mic gain tuning. Taken
            // here for the same reason, so the chime can't count towards it either.
            val micLevel = if (detection.wakeWordId != "manual_wake" && config.wakeMicLevelReport) {
                WakeMicLevel.measure(
                    output = microphone.outputLevel,
                    raw = microphone.level,
                    calibrationOffsetDb = config.wakeLevelOffsetDb,
                    micGainDb = config.micGain,
                    score = detection.score,
                    threshold = config.detectionThreshold,
                    wakeWord = detection.wakeWord,
                )
            } else null

            // Keep audio immediately while the devices vote. Only the winner streams it.
            // A checked turn must also wait for TRANSCRIBE before sounding ready.
            // A spoken wake word starts with its own audio when the setting is on; the setting
            // takes effect from here, so a change needs no restart.
            syncPreRoll()
            val spoken = detection.wakeWordId != "manual_wake"
            val recovered = mark != null || detection.verifyPlayback || detection.verifyPair
            if (!current() || (spoken && config.isMuted)) {
                kept?.cancel()
                return
            }
            if (recovered && (!preRoll.isRunning || !config.sendWakeWordAudio)) {
                kept?.cancel()
                return
            }
            val playing = config.sendspinPlaying || MusicPlayerService.sInstance?.playingNow == true
            val levels = microphone.level.wakeLevels()
            val processed = microphone.outputLevel.wakeLevels()
            val voteLevel = MicLevelMonitor.calibrated(WakePreview.vote(levels, processed, playing), config.wakeLevelOffsetDb)
            // A detection this device is sure of skips Home Assistant's check: no wake word audio
            // goes with it, so the request is ready sooner. Borderline ones are still checked.
            val check = WakeCheckPolicy.needsCheck(
                config.skipWakeCheckWhenSure, detection.score, config.wakeWordThreshold,
                closeFaceLooking = config.lookToTalkActiveThreshold != null,
                nearMiss = recovered || kept != null || WakePreview.backgroundRisk(levels, processed),
                riseDb = levels.rise,
            )
            if (spoken && kept == null && preRoll.isRunning && !check) {
                Timber.i("Wake word sure (score=${detection.score}, threshold=${config.wakeWordThreshold}, face=${config.lookToTalkActiveThreshold != null}), skipping Home Assistant's check")
            }
            buffer = (kept ?: when {
                !spoken || !preRoll.isRunning -> DetectionBuffer(microphone.audio, scope)
                check -> DetectionBuffer(preRoll, trimQuiet = !playing && !recovered)
                else -> DetectionBuffer.command(preRoll, System.currentTimeMillis() - detection.timestamp)
            }).also { detectionBuffer = it }
            if (mark != null && ((buffer?.preRollMs ?: 0) < 1500 || buffer?.hasOpenWakeTap != true)) return
            if (!current()) return
            if (spoken) Timber.i("Wake buffer checkedMs=%d music=%s recovered=%s",
                buffer?.preRollMs ?: 0, playing, recovered)
            // The device's own music goes down now, so the command is heard over it; it comes
            // back up when the pipeline ends, or below if this device doesn't answer. Only for a
            // confirmed spoken wake word: never a manual wake, nor one the camera helped through.
            val duck = !recovered && WakeDuckPolicy.isConfirmedWake(detection.wakeWordId, detection.score, config.wakeWordThreshold)
            preview = WakePreview.show(spoken, config.isMuted, duck && !check && kept == null, playing, levels, processed)
            if (preview) listeningIndicator.update(WakePreview.OWNER, true)
            val earlyMusic = playing && kept == null && !config.isMuted &&
                PlaybackWake.earlyDuck(detection, levels, processed)
            if (duck || earlyMusic) LocalWakeDuck.hold(config)
            else Timber.i("Wake (${detection.wakeWordId}, score=${detection.score}) not a confirmed wake word, music left as it is")
            // A chime here can attenuate the word ending the verifier still needs.
            val cue = WakeCue.plan(spoken, buffer?.preRollMs ?: 0, config.chimeOnlyWhenAnswering)
            if (!current()) return
            if (cue == WakeCue.IMMEDIATE) playWakeWordDetectionSound()
            if (!current()) return
            val arbitrationStart = System.currentTimeMillis()

            val won = (trialVote ?: VacaUdpBroadcast.instance)?.arbitrateWakeWord(
                detection.score,
                voteLevel,
                contest = contest && detection.wakeWordId != "manual_wake",
                // Only send a vote, never a face, distance or microphone history.
                foreground = !recovered && !WakePreview.backgroundRisk(levels, processed) && levels.foreground(config.lookToTalkActiveThreshold != null) &&
                    (!playing || PlaybackWake.foreground(levels, processed)),
                clarity = if (spoken && !recovered) WakePreview.clarity(levels, processed) else null,
                // A lower-bar contender cannot displace a normal wake from a peer.
                overlap = detection.verifyOverlap || (mark != null && mark.score < config.wakeWordThreshold),
                duck = duck,
                requireDecision = mark != null,
            ) ?: (mark == null)
            if (mark != null && (detectionBuffer !== buffer || buffer?.hasOpenWakeTap != true)) return
            val accepted = current() && WakePreview.mayStream(won, spoken, config.isMuted, clientId.isNotEmpty())
            Timber.i("Wake vote id=%d elapsedMs=%d preview=%s accepted=%s", detection.timestamp,
                SystemClock.elapsedRealtime() - voteStarted, preview, accepted)
            micLevel?.let { sendWakeMicLevel(it, answered = accepted) }
            if (!accepted) {
                if (!won) Timber.i("Another device is nearer to the speaker, not starting audio pipeline")
                return
            }
            // Keep the baseline from before the command, duck and spoken reply.
            followUpMinimum = if (spoken) processed.followUpMinimum() else SpeechOnsetDetector.MIN_LEVEL_DBFS
            if (recovered && playing) LocalWakeDuck.hold(config)
            if (cue == WakeCue.WON && current()) {
                // Once the devices took a while to agree, the person is likely already speaking:
                // the sound plays without turning the microphone down, so their words aren't lost.
                val late = System.currentTimeMillis() - arbitrationStart > LATE_CHIME_MS
                playWakeWordDetectionSound(suppressMic = !late)
            }

            if (!current()) return
            if (mark == null && audioPipeline != null) {
                audioPipeline?.stop()
                audioPipeline = null
            }

            // if wake up on ww, send event
            if (config.screenOnWakeWord) {
                config.screenOn = true
                config.screenSaver = false
            }
            audioLogManager.onWakeWordDetected(detection.timestamp, detection.wakeWord, detection.score, level)
            // For "whisper back": how loud the wake word was, and how far away the face seen then.
            if (spoken && level != null && config.wakeLevelCalibrated) {
                val heardAt = SystemClock.elapsedRealtime()
                WakeVoice.record(heardAt, level, FacePresence.recentFaceHeight(heardAt)?.let { ReplyVolume.distanceFromFaceHeight(it) })
            } else {
                WakeVoice.clear()
            }
            // Someone else's request just started on another device, so this one is a different
            // person (another room, say). Home Assistant would refuse it as a repeat of that wake
            // word, so it goes in under a name of its own.
            val separateWakeUp = VacaUdpBroadcast.instance
                ?.anotherDeviceAnsweredWithin(HA_WAKE_WORD_COOLDOWN_MS) == true
            if (separateWakeUp) Timber.i("Another device answered moments ago, starting as a separate request")
            // The chime and teardown may suspend after the vote.
            if (!current() || !WakePreview.mayStream(won, spoken, config.isMuted, clientId.isNotEmpty())) return
            if (mark != null && (cue != WakeCue.READY || buffer?.hasOpenWakeTap != true ||
                    detectionBuffer !== buffer || separateWakeUp || !current())) return
            startAudioPipeline(PipelineStartMode.WAKE_WORD_DETECTED, detection.timestamp, buffer,
                captureGeneration = captured, separateWakeUp = separateWakeUp, checkedGeneration = generation.takeIf { cue == WakeCue.READY })
            buffer = null // the pipeline owns it now
        } finally {
            if (preview) listeningIndicator.update(WakePreview.OWNER, false)
            arbitratingWakeWord = false
            buffer?.let {
                it.cancel()
                if (detectionBuffer === it) detectionBuffer = null
                // No pipeline was started (lost arbitration, or an error).
                LocalWakeDuck.release(config)
            }
        }
    }

    suspend fun playWakeWordDetectionSound(suppressMic: Boolean = true) {
        if (config.wakeWordSound != "none") {
            try {
                val soundUri = currentWakeWordSoundUri ?: resolveWakeSoundUri(config.wakeWordSound)

                if (soundUri != null) {
                    if (config.suppressWakeSound && suppressMic) {
                        // Undispatched, so the microphone is already turned down by the time the
                        // sound plays; it comes back up when the player reports the sound ended.
                        scope.launch(start = CoroutineStart.UNDISPATCHED) {
                            microphone.suppressor.suppressWhilePlaying(
                                mediaManager.soundPlayer.state.map { it != Player.STATE_ENDED }
                            )
                        }
                    }
                    mediaManager.soundPlayer.play(soundUri)
                }

                Timber.i("Started wake word sound")
                scope.launch {
                    // The player may already be sitting at STATE_ENDED from a previous play of
                    // this same (cached) sound, so wait for it to actually leave ENDED first -
                    // confirming this playback has genuinely (re)started - before waiting for it
                    // to end again.
                    mediaManager.soundPlayer.state.first { it != Player.STATE_ENDED }
                    mediaManager.soundPlayer.state.first { it == Player.STATE_ENDED }
                    Timber.i("Ended wake word sound")
                }
            } catch (e: Exception) {
                Timber.e("Error playing wake word sound: ${e.message.toString()}")
            }
        }
    }

    private fun resolveWakeSoundUri(id: String): android.net.Uri? {
        if (id == "none") return null
        
        val sound = config.availableWakeSounds.find { it.id == id }
        if (sound != null) {
            return if (sound.custom) {
                java.io.File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.SOUNDS_DIR}", sound.filename).toUri()
            } else {
                "asset:///wakeSounds/${sound.filename}".toUri()
            }
        }
        return null
    }

    fun playErrorSound() {
        try {
            scope.launch {
                mediaManager.soundPlayer.play("asset:///other/error.mp3".toUri())
            }
        } catch (e: Exception) {
            Timber.e("Error playing error sound: ${e.message.toString()}")
        }
    }


    @Synchronized fun muteMicrophone(muted: Boolean) {
        val silenceWake = muted || playbackMuted
        if (silenceWake) {
            chimeGeneration.incrementAndGet()
            closeFollowUpWindow()
        }
        runCatching {
            microphone.setMuted(muted)
            wakeWordHandler?.setMuted(silenceWake)
            preRoll.setMuted(silenceWake)
            microphone.level.reset()
            microphone.outputLevel.reset()
            microphone.replyEvidence.reset()
        }.onFailure { e ->
            Timber.e(e, "Error setting wake word engine muted=$muted")
        }
    }


    suspend fun handleAudioStart(packet: WyomingPacket) {
        startAudioPipeline(PipelineStartMode.START_STREAM_TTS)
        audioPipeline?.processAudioPipelineMessage(packet)
    }

    suspend fun handleTranscribe(packet: WyomingPacket) {
        startAudioPipeline(PipelineStartMode.REQUESTED_BY_SERVER)
        audioPipeline?.processAudioPipelineMessage(packet)
    }

    @OptIn(ExperimentalAtomicApi::class)
    fun startAudioPipeline(
        startStage: PipelineStartMode,
        eventId: Long = System.currentTimeMillis(),
        // Audio kept since the wake word was heard; the pipeline streams it, then live audio.
        buffer: DetectionBuffer? = null,
        // A follow-up request: the follow-up window that heard it, whose audio it streams.
        followUp: FollowUpWindow? = null,
        // Another device answered someone else moments ago (see SatelliteAudioPipeline.separateWakeUp).
        separateWakeUp: Boolean = false,
        checkedGeneration: Long? = null,
        captureGeneration: Long = microphone.generation,
    ) {
        // Anything else that starts (a wake word, an announcement) closes the follow-up window.
        if (followUp == null) closeFollowUpWindow(replaced = true)
        if (startStage == PipelineStartMode.WAKE_WORD_DETECTED) followUpsInChain = 0
        if (audioPipeline != null) {
            audioPipeline?.stop()
            audioPipeline = null
        }
        followUp?.let { followUpFeed = it }
        val audio = buffer?.frames ?: followUp?.frames ?: microphone.audio
        // A client id is just a remote port. Pin the actual handler for this turn.
        val ownerId = clientId
        val owner = pipelineClient(ownerId)
        val pipeline = object: SatelliteAudioPipeline(context, scope, config, eventId, mediaManager, audio, buffer?.preRollMs ?: 0, separateWakeUp) {
            override fun sendMessage(packet: WyomingPacket) {
                val turn = captureTurn
                if (turn == null) {
                    sendSatelliteMessage(clientId, packet.type, packet.data, packet.payload)
                } else {
                    turn.send(packet.type == WyomingEvent.RUN_PIPELINE,
                        packet.type == WyomingEvent.AUDIO_CHUNK || packet.type == "detection") {
                        if (owner != null && ownerId == clientId && pipelineClient(ownerId) === owner) {
                            owner.writeMessage(packet)
                        }
                    }
                }
            }

            // A pipeline already replaced by a newer one (its teardown running late) must leave the
            // newer one's kept audio and state alone.
            private val superseded get() = audioPipeline.let { it != null && it !== this }

            override fun earlyReplyEvidence(): Boolean =
                this@Satellite.microphone.replyEvidence.state(pipelineId, SystemClock.elapsedRealtime()) == ReplyEvidence.Kind.INDEPENDENT

            override fun nearbyDuringReply(): Boolean {
                if (superseded || this@Satellite.audioPipeline !== this ||
                    mediaManager.alarmPlayer.isSounding() || !mediaManager.voicePlayer.isPlaying()) return false
                val mic = this@Satellite.microphone
                return mic.replyEvidence.state(pipelineId, SystemClock.elapsedRealtime()) != ReplyEvidence.Kind.SELF &&
                    ReplyOverlap.nearby(mic.level.onsetLevels(), mic.outputLevel.onsetLevels())
            }

            private val readyCue = checkedGeneration?.let { ReadyCue(it) }

            override fun onStateChange(state: PipelineStage) {
                Timber.d("Audio pipeline state: $state")
                // Audio delivery has already been released. Do not delay the stream
                // or suppress the microphone over a command that may be underway.
                if (readyCue != null && state == PipelineStage.LISTENING) {
                    val owner = this
                    scope.launch(Dispatchers.Main) {
                        if (captureGeneration == this@Satellite.microphone.generation && readyCue.take(chimeGeneration.get(), audioPipeline === owner,
                                clientId.isNotEmpty(), config.isMuted, canSignalReady)) {
                            playWakeWordDetectionSound(suppressMic = false)
                        }
                    }
                }
                // Safe for a replaced pipeline too: only the one that turned it on can turn it off.
                listeningIndicator.update(pipelineId, ListeningIndicator.showsListening(state, pipelineStartMode))
                if (superseded) return
                audioPipelineLastStateChange = System.currentTimeMillis()
                // Past listening the kept audio is of no use any more.
                if (state.ordinal > PipelineStage.VOICE_STARTED.ordinal) cancelDetectionBuffer()
                // Refresh the diagnostics mode (detect/stream). Without a wake word engine there
                // are no level updates to piggyback on, and the level drops to zero once the
                // pipeline stops listening.
                if (config.diagnosticsEnabled) {
                    val stoppedListening = state.ordinal > PipelineStage.VOICE_STARTED.ordinal
                    val noEngine = wakeWordHandler?.engine == null
                    sendDiagnostics(if (noEngine && stoppedListening) 0f else lastAudioLevel, lastDetectionLevel)
                }
            }

            override fun onAudioLevel(level: Float) {
                // With a wake word engine running its own level updates already cover this.
                if (wakeWordHandler?.engine == null) sendDiagnostics(level, lastDetectionLevel)
            }

            override fun onRequestTranscript(pipelineId: Long, text: String) {
                audioLogManager.onRequest(pipelineId, text)
            }

            override fun onResponseTranscript(pipelineId: Long, text: String) {
                audioLogManager.onResponse(pipelineId, text)
            }

            override fun onErrorMessage(pipelineId: Long, text: String) {
                audioLogManager.onErrorResponse(pipelineId, text)
            }

            override fun onFinish(reason: PipelineEndReason, continueConversation: Boolean) {
                Timber.i("Pipeline ended.  Restarting: $continueConversation")
                if (superseded) return
                cancelDetectionBuffer()
                // A continuing conversation keeps other devices ducked until it really finishes.
                // This device ducked the others when it won arbitration, so it always unducks them.
                // So does this device's own wake word duck (LocalWakeDuck), and barge-in, which goes
                // straight on to a new request, keeps both.
                if (!(reason == PipelineEndReason.END_OF_PIPELINE && continueConversation) && !bargingIn) {
                    config.eventBroadcaster.notifyEvent(Event(VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED, "", ""))
                    LocalWakeDuck.release(config)
                }
                if (reason == PipelineEndReason.END_OF_PIPELINE) {
                    if (continueConversation) {
                        val readMs = silentReplyReadMs
                        scope.launch {
                            while (mediaManager.voicePlayer.isRunning()) {
                                delay(10.milliseconds)
                            }
                            // A reply shown and not spoken (do not disturb): time to read it first.
                            if (readMs > 0) {
                                delay(readMs.milliseconds)
                                if (superseded || audioPipeline == null) return@launch
                            }
                            if (superseded || audioPipeline == null) return@launch
                            if (config.isMuted || clientId.isEmpty()) {
                                config.eventBroadcaster.notifyEvent(Event(VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED, "", ""))
                                LocalWakeDuck.release(config)
                                audioPipeline = null
                                return@launch
                            }
                            // Still held from the first turn; this restarts its failsafe.
                            LocalWakeDuck.refresh(config)
                            startAudioPipeline(PipelineStartMode.CONTINUE_CONVERSATION)
                        }
                        return
                    } else {
                        audioPipeline = null
                    }
                } else {
                    audioPipeline = null

                }
                if (reason == PipelineEndReason.ERRORED && config.wakeWordSound != "none") {
                    playErrorSound()
                }
            }

        }
        pipeline.isFollowUp = followUp != null
        if (startStage != PipelineStartMode.START_STREAM_TTS) {
            pipeline.captureTurn = CaptureTurn(
                captureGeneration, { microphone.generation }, { audioPipeline === pipeline },
                { pipeline.needsCapture }, { remote ->
                    // Closing this run's transport cancels HA's listening task. Never
                    // signal normal EOF or look up a replacement socket to close.
                    try {
                        if (remote) owner?.abortCapture()
                    } finally {
                        pipeline.abortCapture()
                    }
                }, remoteStarted = startStage == PipelineStartMode.REQUESTED_BY_SERVER
            )
        }
        audioPipeline = pipeline
        pipeline.captureTurn?.lost(microphone.generation)
        pipeline.run(startStage)
    }

    /**
     * The follow-up window: after [replied]'s reply has played to the end, listens [seconds] for
     * someone to speak without the wake word, with the listening glow on. If they do, a follow-up
     * request starts (CONTINUE_CONVERSATION) with what they said; if not, it ends quietly: nothing
     * is sent to Home Assistant and no sound plays. Wake word detection runs throughout, and a
     * wake word, or anything Home Assistant starts, closes the window.
     */
    private fun openFollowUpWindow(seconds: Int, replied: SatelliteAudioPipeline) {
        closeFollowUpWindow()
        val windowId = System.currentTimeMillis()
        lateinit var handle: FollowUpWindowJob
        handle = FollowUpWindowJob(scope.launch(start = CoroutineStart.LAZY) {
            var window: FollowUpWindow? = null
            var handedOver = false
            try {
                // The reply's last audio is still playing out; listen once it has, as continue
                // conversation does.
                withTimeoutOrNull(FOLLOW_UP_PLAYOUT_WAIT_MS.milliseconds) {
                    while (mediaManager.voicePlayer.isRunning()) delay(10.milliseconds)
                }
                if (audioPipeline != null || clientId.isEmpty() || config.isMuted) return@launch
                // Still held from the request; this restarts its failsafe.
                LocalWakeDuck.refresh(config)
                val minimum = followUpMinimum
                val noisy = minimum >= -34f
                val captured = microphone.generation
                window = FollowUpWindow(microphone.audio, scope,
                    detector = SpeechOnsetDetector(minLevelDbfs = minimum,
                        minSpeechMs = if (noisy) 280 else SpeechOnsetDetector.MIN_SPEECH_MS),
                    preRollMs = if (noisy) 640 else FollowUpWindow.DEFAULT_PRE_ROLL_MS)
                listeningIndicator.update(windowId, true)
                Timber.i("FollowUp: listening ${seconds}s without the wake word (follow-up ${followUpsInChain + 1} of ${FollowUpPolicy.MAX_FOLLOW_UPS}, after reply [${replied.pipelineId}])")
                if (!window.awaitSpeech(seconds * 1000L)) {
                    Timber.i("FollowUp: no speech in ${seconds}s, back to wake word listening")
                    return@launch
                }
                if (audioPipeline != null || handle.replaced || clientId.isEmpty() || config.isMuted) return@launch
                if (captured != microphone.generation) return@launch
                followUpsInChain++
                Timber.i("FollowUp: speech started, sending follow-up $followUpsInChain to Home Assistant")
                handedOver = true
                // Same id as the window, so the listening glow carries straight on.
                startAudioPipeline(PipelineStartMode.CONTINUE_CONVERSATION, windowId, followUp = window, captureGeneration = captured)
            } finally {
                if (!handedOver) {
                    window?.cancel()
                    listeningIndicator.update(windowId, false)
                    if (!handle.replaced && audioPipeline == null) {
                        config.eventBroadcaster.notifyEvent(Event(VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED, "", ""))
                        LocalWakeDuck.release(config)
                    }
                }
            }
        })
        followUpWindowJob = handle
        handle.job.start()
    }

    /**
     * Closes the follow-up window if it is listening; a follow-up already sent carries on.
     * [replaced]: something else is starting and sees to the ducking, which is then left alone.
     */
    private fun closeFollowUpWindow(replaced: Boolean = false) {
        followUpWindowJob?.let {
            if (it.job.isActive) Timber.d("FollowUp: window closed")
            if (replaced) it.replaced = true
            it.job.cancel()
        }
        followUpWindowJob = null
    }

    private suspend fun handleStopWord() {
        if (audioPipeline != null && audioPipeline?.pipelineStage == PipelineStage.STREAMING_TTS) {
            audioPipeline?.stop()
            audioPipeline = null
        }

        if (mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
        }
    }

    /**
     * Home Assistant's interrupt button. Stops whatever of the assistant is in the way: its reply
     * (also while the reply is still on its way from Home Assistant, which the stop word doesn't
     * cover), its spoken audio, the follow-up window and an alarm. A request still being listened
     * to or worked on is left alone, so a half-heard command is never sent.
     *
     * It never pauses music. Music this device's own wake word ducked comes back up as the request
     * ends; if nothing is left running, the duck is released here too, so it can't stay down.
     * What it did goes to Home Assistant as a media action (vaca_media_action there).
     */
    private suspend fun handleInterrupt() {
        val pipeline = audioPipeline
        val stage = pipeline?.pipelineStage
        val stopped = mutableListOf<String>()
        if (pipeline != null && stage != null && stage.ordinal >= PipelineStage.AWAITING_TTS.ordinal &&
            stage != PipelineStage.ENDED) {
            stopAudioPipeline()
            stopped += "reply"
        }
        if (mediaManager.voicePlayer.isPlaying()) {
            mediaManager.voicePlayer.forceStop()
            stopped += "voice"
        }
        if (followUpWindowJob?.job?.isActive == true && audioPipeline == null) {
            closeFollowUpWindow()
            stopped += "follow_up"
        }
        if (mediaManager.alarmPlayer.isSounding()) {
            handleAlarmAction(false)
            stopped += "alarm"
        }
        // Nothing of the assistant left: the music must not stay ducked.
        val released = audioPipeline == null && !arbitratingWakeWord && LocalWakeDuck.held
        if (released) {
            config.eventBroadcaster.notifyEvent(Event(VacaUdpBroadcast.EVENT_PIPELINE_COMPLETED, "", ""))
            LocalWakeDuck.release(config)
        }
        Timber.i("Interrupt: stopped ${stopped.ifEmpty { listOf("nothing") }} (stage ${stage ?: "none"})${if (released) ", music duck released" else ""}")
        sendMediaAction("interrupt", "interrupt_button") {
            put("stopped", stopped.joinToString(",").ifEmpty { "nothing" })
            put("stage", stage?.name?.lowercase() ?: "none")
            put("duck_released", released)
        }
    }

    fun stopAudioPipeline() {
        closeFollowUpWindow()
        audioPipeline?.stop()
        audioPipeline = null
    }

    // *************************************************************************
    // Custom Events
    // *************************************************************************
    private suspend fun customEventHandler(clientId: String, packet: WyomingPacket) {
        val eventType = packet.getProp("event_type")

        when (eventType) {
            WyomingCustomEventType.ACTION -> handleAction(packet.getProp("action"), packet)
            WyomingCustomEventType.SETTINGS -> handleSettings(packet.getProp("settings"))
            WyomingCustomEventType.CAPABILITIES -> handleCapabilities(clientId)
        }
    }

    @OptIn(ExperimentalAtomicApi::class)
    private suspend fun handleAction(action: String, packet: WyomingPacket) {
        Timber.d("Action received: $action")
        runCatching {
            val payloadStr = packet.getProp("payload")
            when (action) {
                "play-media", "play", "pause", "stop", "set-volume" -> { handleMediaPlayerAction(action, payloadStr) }
                "toast-message" -> if (payloadStr.isNotEmpty()) {
                    val msg = Json.parseToJsonElement(payloadStr).jsonObject["message"]?.jsonPrimitive?.content ?: ""
                    BroadcastSender.sendBroadcast(context, BroadcastSender.TOAST_MESSAGE, msg)
                }
                "interrupt" -> {
                    Timber.d("Interrupt received")
                    handleInterrupt()
                    BroadcastSender.sendBroadcast(context, BroadcastSender.STOP_WORD_DETECTED)
                }
                "refresh" -> config.eventBroadcaster.notifyEvent(Event("refresh", "", ""))
                "get-logs" -> scope.launch { handleGetLogs(payloadStr) }
                "wake" -> scope.launch {
                    handleWakeWordDetection(WakeWordEngineProvider.WakeWordDetection(
                        wakeWordId = "manual_wake",
                        wakeWord = "Manual Wake",
                        detected = true,
                        score = 1.0f,
                        timestamp = System.currentTimeMillis(),
                    ))
                }
                "alarm" -> if (payloadStr.isNotEmpty()) {
                    val payload = Json.parseToJsonElement(payloadStr).jsonObject
                    handleAlarmAction(payload["activate"]?.jsonPrimitive?.booleanOrNull ?: false)
                }
                "navigate" -> if (payloadStr.isNotEmpty()) {
                    val url = Json.parseToJsonElement(payloadStr).jsonObject["url"]?.jsonPrimitive?.content ?: ""
                    if (url.isNotEmpty()) config.eventBroadcaster.notifyEvent(Event("navigate", "", url))
                }
            }
        }.onFailure { Timber.e("Failed to handle custom action $action: $it") }
    }

    // Action "get-logs", optional payload: {"lines": 500, "level": "V|D|I|W|E|F", "request_id": "..."}.
    // Replies with a custom event of type "logs": data {timestamp, request_id, lines, level, error?}
    // and the log text (UTF-8) as the binary payload.
    private suspend fun handleGetLogs(payloadStr: String) {
        val req = if (payloadStr.isNotEmpty()) Json.parseToJsonElement(payloadStr).jsonObject else null
        val requestId = req?.get("request_id")?.jsonPrimitive?.contentOrNull ?: ""
        val lines = req?.get("lines")?.jsonPrimitive?.intOrNull ?: LogcatReader.DEFAULT_LINES
        val level = req?.get("level")?.jsonPrimitive?.contentOrNull ?: "V"

        try {
            val result = LogcatReader.read(lines, level)
            sendCustomEvent(WyomingCustomEventType.LOGS, buildJsonObject {
                put("timestamp", isoNow())
                put("request_id", requestId)
                put("lines", result.lines)
                put("level", result.level)
            }, result.text.toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            sendCustomEvent(WyomingCustomEventType.LOGS, buildJsonObject {
                put("timestamp", isoNow())
                put("request_id", requestId)
                put("lines", 0)
                put("error", e.message ?: e.toString())
            })
        }
    }

    private suspend fun handleMediaPlayerAction(action: String, payloadStr: String) {
        if (action != "set-volume") sendMediaAction(action, "home_assistant")
        withContext(Dispatchers.Main) {
            when (action) {
                "play-media" -> if (payloadStr.isNotEmpty()) {
                    val payload = Json.parseToJsonElement(payloadStr).jsonObject
                    val url = payload["url"]?.jsonPrimitive?.contentOrNull ?: ""
                    val volume = payload["volume"]?.jsonPrimitive?.floatOrNull ?: 90f
                    mediaManager.musicPlayer.play(url, volume)
                }
                "play" -> mediaManager.musicPlayer.resume()
                "pause" -> mediaManager.musicPlayer.pause()
                "stop" ->  mediaManager.musicPlayer.stop()
                "set-volume" -> if (payloadStr.isNotEmpty()) {
                    val volume = Json.parseToJsonElement(payloadStr).jsonObject["volume"]?.jsonPrimitive?.floatOrNull ?: 90f
                    if (config.sendspinPlaying) {
                        // Sendspin audio is what is playing, so it is the volume that is meant.
                        config.eventBroadcaster.notifyEvent(Event("sendspinSetVolume", "", volume))
                    } else {
                        mediaManager.musicPlayer.setVolume(volume)
                    }
                }
            }
        }
    }

    private suspend fun handleAlarmAction(enable: Boolean) {
        withContext(Dispatchers.Main) {
            if (enable) {
                val alarm = config.availableAlarms.find { it.id == config.alarmSound }
                val mediaUri = if (alarm != null) {
                    if (alarm.custom) {
                        java.io.File("${context.filesDir}/${CustomFileDownloader.CUSTOM_DIR}/${CustomFileDownloader.ALARMS_DIR}", alarm.filename).toUri().toString()
                    } else {
                        "asset:///alarm/${alarm.filename}"
                    }
                } else {
                    "asset:///alarm/default.mp3"
                }

                mediaManager.alarmPlayer.start(mediaUri)
                config.eventBroadcaster.notifyEvent(Event("screenWake", "", ""))
            } else {
                mediaManager.alarmPlayer.stop()
            }
            sendSetting("alarm", enable)
        }
    }

    private fun handleSettings(settings: String) {
        config.processSettings(settings)
        config.initSettings = true
    }

    fun sendCapabilities() {
        handleCapabilities(clientId)
    }

    private fun handleCapabilities(clientId: String) {
        val capabilitiesBuilder = WyomingCapabilitiesBuilder(deviceManager)
        sendSatelliteMessage(clientId,"capabilities", capabilitiesBuilder.buildInfo())
    }

    // *************************************************************************
    // Send messages
    // *************************************************************************
    fun sendStatus(data: JsonObject) {
        sendCustomEvent(WyomingCustomEventType.STATUS, data)
    }

    // Sends every setting changed on the device that HA has not been told about. Anything that
    // cannot be sent yet (satellite not running) stays queued for the next time this is called.
    private fun sendPendingSettings() {
        if (state != SatelliteState.RUNNING) {
            if (config.pendingHaSettings.isNotEmpty()) {
                Timber.w("Settings not sent to HA yet (satellite $state): ${config.pendingHaSettings.keys}")
            }
            return
        }
        for (key in config.pendingHaSettings.keys.toList()) {
            val value = config.pendingHaSettings[key] ?: continue
            try {
                sendSetting(key, value)
                Timber.i("Sent setting to HA: $key=$value")
                // Only drop it if a newer value has not been queued in the meantime.
                config.pendingHaSettings.remove(key, value)
            } catch (e: Exception) {
                Timber.e("Failed to send setting $key to HA: $e")
            }
        }
    }

    fun sendSetting(name: String, value: Any) {
        sendCustomEvent(WyomingCustomEventType.SETTINGS, buildJsonObject {
            put("timestamp", isoNow())
            putJsonObject("settings") {
                when (value) {
                    is String -> put(name, value)
                    is Boolean -> put(name, value)
                    is Number -> put(name, value)
                    is JsonElement -> put(name, value)
                }
            }
        })
    }

    fun sendEvent(type: String, data: JsonObject, payload: ByteArray = ByteArray(0)) {
        sendSatelliteMessage(clientId, type, data, payload)
    }

    /**
     * Sends how loud a wake word reached this device to Home Assistant, for its "Wake mic level"
     * sensor. [answered] is whether this device went on to answer it.
     */
    private fun sendWakeMicLevel(reading: WakeMicLevel, answered: Boolean) {
        Timber.i("Wake mic level: %.1f dBFS after gain %d dB (raw %s dBFS, clipped %.2f%%, score %.2f), %s".format(
            reading.levelDbfs, reading.micGainDb, reading.rawDbfs?.let { "%.1f".format(it) } ?: "?",
            reading.clippedPercent, reading.score, if (answered) "answered" else "did not answer"))
        try {
            sendCustomEvent(WAKE_MIC_LEVEL_EVENT, buildJsonObject {
                put("time", DateTimeFormatter.ISO_INSTANT.format(Instant.now()))
                put("level_dbfs", reading.levelDbfs)
                put("clipped_pct", reading.clippedPercent)
                reading.rawDbfs?.let { put("raw_dbfs", it) }
                reading.calibratedDb?.let { put("calibrated_db", it) }
                put("mic_gain", reading.micGainDb)
                put("score", reading.score)
                put("threshold", reading.threshold)
                put("wake_word", reading.wakeWord)
                put("answered", answered)
            })
        } catch (e: Exception) {
            Timber.w("Wake mic level report failed: ${e.message}")
        }
    }

    /**
     * Tells Home Assistant something happened to this device's music ([action]: duck, unduck,
     * pause, play, stop, interrupt...) and what caused it ([source]), for debugging what pauses or
     * lowers it. Fired there on the event bus as vaca_media_action.
     */
    fun sendMediaAction(action: String, source: String, extra: JsonObjectBuilder.() -> Unit = {}) {
        try {
            sendCustomEvent(MEDIA_ACTION_EVENT, buildJsonObject {
                put("time", isoNow())
                put("action", action)
                put("source", source)
                put("music_playing", MusicPlayerService.sInstance?.playingNow == true)
                put("sendspin_playing", config.sendspinPlaying)
                extra()
            })
        } catch (e: Exception) {
            Timber.w("Media action report failed: ${e.message}")
        }
    }

    fun sendCustomEvent(type: String, data: JsonObject, payload: ByteArray = ByteArray(0)) {
        sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
            put(EVENT_TYPE, type)
            put("data", data)
        }, payload)
    }



    // *************************************************************************
    // ****
    // *************************************************************************
    @SuppressLint("DiscouragedApi")
    private suspend fun warmUpAudioResources() {
        withContext(Dispatchers.Main) {
            mediaManager.soundPlayer.preload("asset:///other/error.mp3".toUri())

            if (config.wakeWordSound != "none") {
                val newUri = resolveWakeSoundUri(config.wakeWordSound)

                if (newUri != null && newUri != currentWakeWordSoundUri) {
                    currentWakeWordSoundUri?.let { oldUri ->
                        mediaManager.soundPlayer.unload(oldUri)
                    }
                    mediaManager.soundPlayer.preload(newUri)
                    currentWakeWordSoundUri = newUri
                }
            } else {
                currentWakeWordSoundUri?.let { oldUri ->
                    mediaManager.soundPlayer.unload(oldUri)
                    currentWakeWordSoundUri = null
                }
            }
        }
    }

    suspend fun startSensorMonitor() {
        sensorJob = scope.launch {
            deviceManager.sensors.collect { data ->
                val data = buildJsonObject {
                    put("timestamp", Date().toString())
                    putJsonObject("sensors") {
                        // TODO: Use a formalized sensor mapping schema instead of manual type checking and casting.
                        data.forEach { (key, value) ->
                            when (value) {
                                is Boolean -> put(key, value)
                                is Number -> put(key, value.toFloat())
                                else -> {
                                    if (Helpers.isNumber(value.toString())) {
                                        put(key, value.toString().toFloat())
                                    } else {
                                        put(key, value.toString())
                                    }
                                }
                            }
                        }
                    }
                }
                sendStatus(data)
            }
        }
        scope.launch {
            deviceManager.sensorsManager.requestSensorUpdates()
            startMotionDetection(delay=2)
        }


    }

    suspend fun startMotionDetection(delay: Int = 0) {
        // Start motion sensor
        if (deviceInfo.hardware.hasFrontCamera) {
            if (config.motionDetectionMode != "none") {
                if (deviceManager.camera.currentAvailability() == CameraAvailability.NO_PERMISSION) {
                    Timber.w("Motion detection enabled but camera permission not granted, requesting")
                    BroadcastSender.sendBroadcast(context, BroadcastSender.OPEN_PERMISSION_SCREEN, Manifest.permission.CAMERA)
                    return
                }
                delay(delay.seconds)  // Add delay to camera start to let app start up
                // Reuse the existing detector rather than leaking it - this can be called again
                // (e.g. on screenOn) while one is already running.
                if (motionTask == null) {
                    motionTask = MotionDetector(deviceManager.camera, config)
                }
                motionTask?.start()
            }
        }
    }

    suspend fun stopMotionDetection() {
        motionTask?.stop()
        motionTask?.release()
        motionTask = null
    }

    suspend fun stopSensors() {
        sensorJob?.cancel()
        stopMotionDetection()
    }

    fun sendDiagnostics(audioLevel: Float, detectionLevel: Float) {
        lastAudioLevel = audioLevel
        lastDetectionLevel = detectionLevel
        val wakeWordName = if (config.wakeWord == "") "None" else config.wakeWord.replace("_", " ").capitalizeWords()
        if (config.diagnosticsEnabled) {
            val data = DiagnosticInfo(
                show = config.diagnosticsEnabled,
                engine = config.wakeWordEngine,
                audioLevel = AudioDSP().linearToDbfs(audioLevel),
                detectionLevel = detectionLevel * 10,
                detectionThreshold = config.wakeWordThreshold * 10,
                wakeWord = wakeWordName,
                muted = config.isMuted,
                // Detecting only applies while a wake word engine is actually running - with no
                // wake word set the mic is only open to stream, so otherwise nothing is shown.
                mode = if (microphone.exhausted.value) {
                    AudioRouteOption.NONE
                } else if (audioPipeline?.isListening == true) {
                    AudioRouteOption.STREAM
                } else if (wakeWordHandler?.state == WakeWordHandlerState.RUNNING && wakeWordHandler?.engine != null && wakeWordHandler?.muted == false) {
                    AudioRouteOption.DETECT
                } else {
                    AudioRouteOption.NONE
                },
                motionDetectionMode = config.motionDetectionMode,
                activeMic = AudioInRouter.activeMicInput,
                recordingWakewordEnabled = config.recordingWakewordEnabled,
                audioLog = audioLogManager.getLog()
            )
            val event = Event("diagnosticStats", "", data)
            config.eventBroadcaster.notifyEvent(event)
        }
    }

    override fun onEventTriggered(event: Event) {
        when (event.eventName) {
            // A setting changed on the device (Configuration screen): tell HA, under its settings key.
            "sendSettingToHA" -> sendPendingSettings()
            "requestSettings" -> {
                scope.launch {
                    if (clientId != "") {
                        sendSatelliteMessage(clientId, WyomingEvent.CUSTOM_EVENT, buildJsonObject {
                            put(EVENT_TYPE, WyomingCustomEventType.SETTINGS)
                        })
                    }
                }
            }
            // The selected audio devices (-1 = automatic), whoever changed them - HA or the
            // on-device settings.
            "audioInputId", "audioOutputId" -> sendAudioSettingsIfChanged()
            // Granted after the satellite started (it is not requested outside onboarding), so
            // the wake word engine was skipped at startup - start it now.
            // Camera granted after startup - motion detection was skipped without it.
            "hasCameraPermission" -> {
                if (event.newValue == true) scope.launch { startMotionDetection() }
            }
            "recordAudioPermissionGranted" -> {
                if (wakeWordHandler?.state != WakeWordHandlerState.RUNNING) {
                    scope.launch { restartWakeWordDetection() }
                }
            }
            "playRecording" -> {
                (event.newValue as? Long)?.let { eventId ->
                    audioLogManager.playRecording(eventId)
                }
                sendDiagnostics(0f, 0f)
            }
            "toggleRecording" -> {
                config.recordingWakewordEnabled = !config.recordingWakewordEnabled
                sendDiagnostics(0f, 0f)
            }
        }
    }

    companion object {
        fun isoNow(): String = DateTimeFormatter.ISO_INSTANT.format(Instant.now())

        // Sent with true when this device starts listening to the user and false when it stops.
        const val EVENT_ASSIST_LISTENING = "assistListening"

        // Custom event with how loud each wake word reached this device (see sendWakeMicLevel).
        const val WAKE_MIC_LEVEL_EVENT = "wake_mic_level"

        // Custom event for each thing done to this device's music, and why (see sendMediaAction).
        const val MEDIA_ACTION_EVENT = "media_action"

        private const val AUDIO_DEVICE_DEBOUNCE_MS = 1000L

        // With "chime only when answering": a wake sound later than this after the wake word plays
        // without turning the microphone down, as the person is likely already speaking.
        private const val LATE_CHIME_MS = 150L

        // Bounds on automatic recovery after the wake word engine fails on its own - see
        // handleWakeWordEngineFailure().
        private const val MAX_WAKE_WORD_ENGINE_RESTART_ATTEMPTS = 3
        private const val WAKE_WORD_ENGINE_RESTART_DELAY_MS = 2000L

        // Barge-in: the longest it waits for the old reply to stop before starting the new request.
        private const val BARGE_IN_SETTLE_MS = 1500L

        // Home Assistant refuses a wake word it accepted within this long as a duplicate (its
        // WAKE_WORD_COOLDOWN is 2 s), with a little room for the network.
        private const val HA_WAKE_WORD_COOLDOWN_MS = 2_500L

        // Follow-up window: the longest it waits for the reply's last audio to play out.
        private const val FOLLOW_UP_PLAYOUT_WAIT_MS = 5000L
    }
}
