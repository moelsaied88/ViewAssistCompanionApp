package com.msp1974.vacompanion.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.audiofx.AcousticEchoCanceler
import androidx.annotation.RequiresPermission
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.FunctionClasses
import com.msp1974.vacompanion.device.UnsupportedFunctionsDevice
import com.msp1974.vacompanion.settings.APPConfig
import timber.log.Timber

object AudioEffectSource {
    const val UNAVAILABLE = "Unavailable"
    const val ANDROID = "Operating System"
    const val WEBRTC = "WebRTC"
}

class MicrophoneInput (
    val context: Context,
    val deviceManager: DeviceManager,
    private val suppressor: MicSuppressor = MicSuppressor(),
    // Fed every frame as it is read, before any processing, so the real loudness can be told.
    private val level: MicLevelMonitor? = null,
    // Fed every frame as it leaves, after WebRTC and the mic gain setting (not while the
    // microphone is turned right down), so the level the engine and Home Assistant get can be told.
    private val outputLevel: MicLevelMonitor? = null,
) : AutoCloseable {

    internal var health: CaptureHealth? = null

    internal fun policySilenced(): Boolean? {
        if (android.os.Build.VERSION.SDK_INT < 29) return null
        val record = synchronized(audioRecordLock) { if (closed) null else audioRecord } ?: return null
        val result = try {
            record.activeRecordingConfiguration?.isClientSilenced
        } catch (_: RuntimeException) { null }
        return synchronized(audioRecordLock) { if (closed || record !== audioRecord) null else result }
    }

    private val gate = MicGate()
    internal var musicEcho: MusicEcho? = null
    internal var replyEvidence: ReplyEvidence? = null
    internal var replyTurn: () -> Long? = { null }
    private val voiceReference = ShortArray(ReplyEvidence.WINDOW)
    private val voiceSource by lazy { EchoReference.shared.source("voice") }
    internal var listeningForCommand: () -> Boolean = { false }
    private val playbackWindow = if (BuildConfig.TEST_BUILD) PlaybackWindow() else null

    init { suppressor.resetGain() }

    private val sampleRateInHz: Int = VACAAudioFormat.SAMPLE_RATE_HZ
    private val channelConfig: Int = VACAAudioFormat.CHANNELS
    private val audioFormat: Int = VACAAudioFormat.ENCODING
    private val config: APPConfig = deviceManager.config

    companion object {
        // Where the gain control and noise suppression come from: WebRTC, or unavailable if it could
        // not be started on this device (the microphone is then not levelled at all). Updated
        // whenever a MicrophoneInput sets up its audio effects.
        var agcSource: String = AudioEffectSource.UNAVAILABLE
            private set
        var nsSource: String = AudioEffectSource.UNAVAILABLE
            private set
        // WebRTC when its echo canceller is on (it handles this app's own playback), else the
        // platform's if one could be attached.
        var aecSource: String  = AudioEffectSource.UNAVAILABLE
            private set

        // The `mic_gain` setting is clamped to this either side of 0 dB.
        private const val MIC_GAIN_LIMIT_DB = 10f

        /** Whether this device has a built-in microphone that records 2 channels ("Use both microphones"). */
        fun hasStereoBuiltInMic(context: Context): Boolean = try {
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC && it.channelCounts.contains(2)
            }
        } catch (e: Exception) {
            false
        }
    }

    // Guards reads/writes of audioRecord: recreateAudioRecord() runs on the main thread (via
    // AudioInRouter's device/route-change callback) while readShort() runs on the wake-word
    // engine's background coroutine - without this, readShort() could observe audioRecord as
    // null mid-swap and throw, permanently killing wake-word capture (see issue #65).
    private val audioRecordLock = Any()
    private var audioRecord: AudioRecord? = null

    // Set (under audioRecordLock, with audioRecord) when the AudioRecord records both built-in
    // microphones as 2 channels; it combines them into the mono frames everything else expects.
    // Null when recording 1 channel.
    private var combiner: StereoMicCombiner? = null

    // Set (under audioRecordLock) by close(). Route-change callbacks arrive on the main thread
    // and can race a close() on another thread - without this, one that had already passed its
    // null check would still recreate the AudioRecord after close() released it, leaving the
    // microphone open for good.
    private var closed = false

    private var aec: AcousticEchoCanceler? = null

    // Null if WebRTC could not be started on this device. Off, the echo cancellation setting
    // leaves AEC3 out of it entirely (noise suppression and gain control stay on). A change to the
    // setting restarts the microphone, which starts WebRTC again with or without it.
    @Volatile
    private var webRtc: WebRtcMicProcessor? = WebRtcMicProcessor.create(config.echoCancellerMode, context)
    private var audioDSP = AudioDSP()
    private val captureClock = CaptureClock()

    // Owns all microphone device selection, the AudioDeviceCallback, and Bluetooth SCO -
    // MicrophoneInput is deliberately blind to any of that beyond calling
    // getPreferredMicrophone() to learn what to capture from and applyPreferredDevice() to
    // route to it. See AudioInRouter for details.
    private val micController = AudioInRouter(context, deviceManager) { onPreferredMicrophoneChanged() }

    private val bufferSize =
        AudioRecord.getMinBufferSize(sampleRateInHz, channelConfig, audioFormat)
    private val stereoBufferSize =
        AudioRecord.getMinBufferSize(sampleRateInHz, AudioFormat.CHANNEL_IN_STEREO, audioFormat)

    val isRecording
        get() = audioRecord?.recordingState == AudioRecord.RECORDSTATE_RECORDING



    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    fun start() {
        synchronized(audioRecordLock) {
            if (!closed && audioRecord == null) {
                micController.start()
                audioRecord = createAudioRecord()
            }
        }
    }

    // Called with audioRecordLock held (from start() or recreateAudioRecord()), so combiner is set
    // together with the AudioRecord it belongs to.
    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun createAudioRecord(): AudioRecord {

        val preferred = micController.getPreferredMicrophone()

        Timber.i(
            "Using microphone: ${preferred.device?.productName} ${AudioInRouter.getDeviceTypeName(preferred.device?.type ?: -1)}, AudioSource: ${VACAAudioFormat.getAudioSourceName(preferred.audioSource)}")

        // "Use both microphones": record the built-in pair as 2 channels and combine them to mono.
        // Anything that goes wrong falls back to the usual single channel.
        if (wantsBothMics(preferred)) {
            try {
                val record = openAudioRecord(preferred, stereo = true)
                if (record.channelCount == 2 && record.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    combiner = StereoMicCombiner()
                    Timber.i("Both microphones: recording 2 channels, combined to mono")
                    return record
                }
                Timber.w("Both microphones: 2-channel recording didn't start (${record.channelCount} channel(s), state ${record.recordingState}), falling back to 1 channel")
                runCatching { record.stop() }
                runCatching { record.release() }
                runCatching { aec?.release() }
                aec = null
            } catch (e: Exception) {
                Timber.w("Both microphones: 2 channels could not be opened (${e.message}), falling back to 1 channel")
            }
        }
        combiner = null
        return openAudioRecord(preferred, stereo = false)
    }

    // Only when the setting is on, capture is from the built-in microphone (not USB, Bluetooth or
    // wired) and that reports a 2-channel input. Elsewhere the setting does nothing.
    private fun wantsBothMics(preferred: PreferredMicrophone): Boolean {
        if (!config.useBothMics) return false
        val device = preferred.device
        if (device != null && device.type != AudioDeviceInfo.TYPE_BUILTIN_MIC) return false
        return hasStereoBuiltInMic(context)
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun openAudioRecord(preferred: PreferredMicrophone, stereo: Boolean): AudioRecord {
        val record = AudioRecord(
            preferred.audioSource,
            sampleRateInHz,
            if (stereo) AudioFormat.CHANNEL_IN_STEREO else channelConfig,
            audioFormat,
            (if (stereo) stereoBufferSize else bufferSize) * 2
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Failed to initialize AudioRecord")
        }
        micController.applyPreferredDevice(record, preferred.device)
        setupAudioEffects(record)
        if (BuildConfig.TEST_BUILD) MicReport.logOnce(context)

        if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
            record.startRecording()
        } else {
            Timber.w("Microphone already started")
        }
        Timber.i("Microphone started")
        if (BuildConfig.TEST_BUILD) MicReport.logActive(record, combinedToMono = stereo && record.channelCount == 2)
        return record
    }

    // Called by AudioInRouter whenever the preferred microphone changes - just
    // restart the AudioRecord so createAudioRecord() picks up the new device/source.
    private fun onPreferredMicrophoneChanged() {
        if (audioRecord == null) return
        Timber.d("Preferred mic changed, restarting AudioRecord")
        recreateAudioRecord()
    }

    // Permission is guaranteed here: this is only reachable via start() or micController's
    // preferred-mic-changed callback, both after RECORD_AUDIO was granted.
    @SuppressLint("MissingPermission")
    private fun recreateAudioRecord() {
        synchronized(audioRecordLock) {
            if (closed || audioRecord == null) return

            audioRecord?.let {
                if (isRecording) it.stop()
                it.release()
            }
            audioRecord = null
            restartWebRtcIfSettingChanged()
            audioRecord = createAudioRecord()
        }
    }

    // The echo cancellation settings only take effect when WebRTC is started, so start it again
    // when they no longer match. Called with audioRecordLock held, before the new AudioRecord is
    // set up (its effects log reads which echo canceller is in use).
    private fun restartWebRtcIfSettingChanged() {
        val current = webRtc ?: return
        val mode = config.echoCancellerMode
        if (current.echoMode == mode) return
        Timber.i("Echo canceller changed to $mode, restarting WebRTC audio processing")
        webRtc = WebRtcMicProcessor.create(mode, context)
        runCatching { current.close() }
            .onFailure { Timber.w(it, "Error releasing WebRTC audio processing") }
    }

    fun readShort(bufferSize: Int = VACAAudioFormat.DEFAULT_BUFFER_SIZE_IN_SHORTS, applyEnhancement: Boolean = true): ShortArray {
        // Snapshot the current record under the lock rather than null-checking then reading -
        // otherwise a concurrent recreateAudioRecord() swap could be observed as null right
        // after the check, throwing and permanently ending the caller's read loop. A mid-swap
        // read now just yields no audio for this frame, same as any other short read.
        val (audioRecord, combiner) = synchronized(audioRecordLock) { this.audioRecord to this.combiner }
        // One processor for the whole read, even if the setting swaps it meanwhile.
        val webRtc = this.webRtc
        if (audioRecord == null) {
            musicEcho?.reset()
            replyEvidence?.reset()
            return ShortArray(0)
        }
        // Recording both microphones: twice the samples (interleaved), combined back to bufferSize
        // mono samples, so every frame from here on is exactly what a 1-channel read gives.
        val audioBuffer = ShortArray(if (combiner != null) bufferSize * 2 else bufferSize)
        val readCount = audioRecord.read(audioBuffer, 0, audioBuffer.size)
        val stale = synchronized(audioRecordLock) { closed || this.audioRecord !== audioRecord }
        val lost = !stale && readCount == AudioRecord.ERROR_DEAD_OBJECT
        health?.let { counters ->
            var silent = readCount > 0
            for (i in 0 until readCount) {
                if (audioBuffer[i] != 0.toShort()) { silent = false; break }
            }
            counters.read(android.os.SystemClock.elapsedRealtime(), readCount, audioBuffer.size,
                silent, stale, lost)
        }
        if (stale) return ShortArray(0)
        if (lost) throw RecorderLost()
        if (readCount > 0) {
            // When the last sample read was recorded, to match the echo reference to it.
            val captureEnd = captureClock.endOfRead(audioRecord, if (combiner != null) readCount / 2 else readCount, sampleRateInHz)
            val frame = if (combiner != null) {
                combiner.combine(audioBuffer, readCount / 2, hold = webRtc?.referenceAudible == true)
            } else {
                audioBuffer.copyOfRange(0, readCount)
            }
            level?.update(frame, sampleRateInHz)
            val tuning = config.voiceTuning.current
            if (BuildConfig.TEST_BUILD) MicReport.level(frame, sampleRateInHz, combiner, tuning)
            if (level != null && applyEnhancement) {
                playbackWindow?.observe(
                    frame, android.os.SystemClock.elapsedRealtime(), MicReport.playbackEnabled(config),
                    sourceId = System.identityHashCode(audioRecord),
                )?.let { android.util.Log.i("JarvisPlayback", "raw $it") }
            }
            if (applyEnhancement) {
                // Every frame goes through WebRTC, even one the gate will silence: the echo
                // canceller takes one reference frame per capture frame, and skipping capture
                // frames while the reference timeline moves on would cost it its alignment.
                val processed = webRtc?.process(frame, captureEnd) ?: frame
                // Too quiet to be speech: send silence. Judged on the raw level, before gain.
                if (!gate.isOpen(frame, config.micMinLevel, tuning.gateHoldMs)) {
                    // Keep elapsed audio time in both histories. A closed gate must not
                    // make an old conversation look like present background noise.
                    musicEcho?.reset()
                    replyEvidence?.reset()
                    return ShortArray(frame.size).also { silence ->
                        outputLevel?.update(silence, sampleRateInHz)
                    }
                }
                // WebRTC levels the signal to a fixed output level; the mic gain setting then
                // raises or lowers that, unless the microphone is being turned right down.
                val micGainDb = config.micGain.toFloat().coerceIn(-MIC_GAIN_LIMIT_DB, MIC_GAIN_LIMIT_DB)
                val suppressed = suppressor.isSuppressed
                // Compare only during an active spoken reply. Read the exact
                // voice track independently of any music still playing.
                replyEvidence?.let { evidence ->
                    val turn = replyTurn()
                    if (turn == null || suppressed || webRtc?.echoCancellation != true) evidence.reset()
                    else {
                        voiceSource.copyWindow(voiceReference, captureEnd, leadFrames = 2)
                        evidence.observe(turn, System.identityHashCode(audioRecord),
                            android.os.SystemClock.elapsedRealtime(), processed, voiceReference)
                    }
                }
                musicEcho?.let { guard ->
                    if (webRtc == null || suppressed || !config.echoCancellation || config.isMuted ||
                        config.wakeLevelCalibration.isActive || (!config.sendspinPlaying &&
                            com.msp1974.vacompanion.players.MusicPlayerService.sInstance?.playingNow != true)) {
                        guard.reset()
                    } else {
                        val report = webRtc.filterMusic(processed, guard, android.os.SystemClock.elapsedRealtime(),
                            System.identityHashCode(audioRecord), listeningForCommand())
                        if (report != null && config.wakeMicLevelReport) {
                            android.util.Log.i("JarvisPlayback", "echo $report")
                        }
                    }
                }
                return suppressor.applyTo(processed, micGainDb).also {
                    webRtc?.noteOutput(it)
                    outputLevel?.update(if (suppressed) ShortArray(it.size) else it, sampleRateInHz)
                }
            }
            musicEcho?.reset()
            replyEvidence?.reset()
            return frame
        }
        musicEcho?.reset()
        replyEvidence?.reset()
        return ShortArray(0)
    }

    fun readFloat(bufferSize: Int = VACAAudioFormat.DEFAULT_BUFFER_SIZE_IN_SHORTS): FloatArray {
        val audioBuffer = readShort(bufferSize)

        if (audioBuffer.isNotEmpty()) {
            return audioDSP.normaliseAudioBuffer(audioBuffer)
        }
        return FloatArray(0)
    }

    private fun setupAudioEffects(record: AudioRecord) {
        val sessionId = record.audioSessionId

        // Gain control and noise suppression are WebRTC's. The platform's own are deliberately not
        // attached: two gain controls in a row would fight each other.
        agcSource = if (webRtc != null) AudioEffectSource.WEBRTC else AudioEffectSource.UNAVAILABLE
        nsSource = agcSource
        aecSource = AudioEffectSource.UNAVAILABLE
        var platformAec = false

        // Catch if issue with audio enhancements and do not load any platform effects.
        // The test build tries the platform echo canceller even on those devices, to see whether
        // it lets the wake word through while the device itself is playing audio.
        val skipHardwareEffects = !BuildConfig.TEST_BUILD &&
            UnsupportedFunctionsDevice.isIssueDevice(FunctionClasses.AUDIO_ENHANCEMENTS)

        if (!skipHardwareEffects) {
            if (AcousticEchoCanceler.isAvailable()) {
                try {
                    aec = AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }
                    platformAec = aec != null
                } catch (e: Exception) {
                    Timber.w("Failed to attach hardware AEC: ${e.message}")
                }
            }
        } else {
            Timber.d("Skipping hardware audio enhancements on this device")
        }

        aecSource = when {
            webRtc?.echoCancellation == true -> AudioEffectSource.WEBRTC
            platformAec -> AudioEffectSource.ANDROID
            else -> AudioEffectSource.UNAVAILABLE
        }

        Timber.i(
            "Audio enhancement - AGC: ${agcSource}, NS: ${nsSource}, AEC: ${aecSource}" +
                (if (platformAec && aecSource != AudioEffectSource.ANDROID) " (platform AEC also attached)" else "")
        )
    }

    override fun close() {
        // Stop route-change callbacks from recreating the AudioRecord before releasing it.
        synchronized(audioRecordLock) { closed = true }

        // Each step is isolated so that a failure in one can never leave the AudioRecord (and so
        // the microphone) held open.
        runCatching { micController.stop() }
            .onFailure { Timber.w(it, "Error stopping microphone controller") }
        runCatching { webRtc?.close() }
            .onFailure { Timber.w(it, "Error releasing WebRTC audio processing") }

        synchronized(audioRecordLock) {
            audioRecord?.let {
                try {
                    if (isRecording) it.stop()
                } catch (e: Exception) {
                    Timber.w(e, "Error stopping AudioRecord")
                } finally {
                    runCatching { it.release() }
                        .onFailure { e -> Timber.w(e, "Error releasing AudioRecord") }
                    audioRecord = null
                }
            }
        }
    }
}
