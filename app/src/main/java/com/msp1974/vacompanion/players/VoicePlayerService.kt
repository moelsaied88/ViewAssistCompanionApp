package com.msp1974.vacompanion.players

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.audiofx.LoudnessEnhancer
import android.os.IBinder
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import com.msp1974.vacompanion.audio.AudioOutputRouter
import com.msp1974.vacompanion.audio.EchoReference
import com.msp1974.vacompanion.audio.PlaybackLead
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.device.FacePresence
import com.msp1974.vacompanion.device.ReplyVolume
import com.msp1974.vacompanion.device.WakeVoice
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import java.nio.ByteBuffer
import java.time.LocalTime
import javax.inject.Inject
import kotlin.math.log10
import kotlin.math.roundToInt


@UnstableApi
@AndroidEntryPoint
class VoicePlayerService : Service(), EventListener {

    @Inject
    lateinit var deviceManager: DeviceManager

    private val config get() = deviceManager.config

    private lateinit var audioManager: AudioManager
    // Volatile: stop() waits on it from a background thread while the service may replace it.
    @Volatile
    private var mediaPlayer: AudioTrack? = null
    @Volatile private var reply: Pair<AudioTrack, PipLevels>? = null

    fun pipLevel(): Int {
        val (track, levels) = reply ?: return 0
        return try {
            if (track !== mediaPlayer || track.playState != AudioTrack.PLAYSTATE_PLAYING) 0
            else levels.at(track.playbackHeadPosition.toLong() and 0xffffffffL)
        } catch (_: IllegalStateException) { 0 } // Released between reads.
    }

    private var focusRequest: AudioFocusRequest? = null
    var hasAudioFocus = false

    var isReady = false
    var isPlaying = false

    // The reply's format and volume, so what is played can be copied to the microphone's echo
    // canceller.
    private val echo = EchoReference.shared.source("voice")
    // When what is written will be heard, so the echo reference is placed at that moment.
    private val playbackLead = PlaybackLead()
    private var rate = DEFAULT_RATE
    private var channels = DEFAULT_CHANNELS
    private var width = DEFAULT_WIDTH
    @Volatile
    private var volume = 1f
    // Makes the current reply louder than its stream's volume ("reply volume by distance"), or null.
    private var loudness: LoudnessEnhancer? = null
    // Frames handed to the current track, to know when all of them have been played.
    @Volatile
    private var framesWritten = 0L

    companion object {
        var sInstance: VoicePlayerService? = null
        const val DEFAULT_RATE = 22050
        const val DEFAULT_CHANNELS = 1
        const val DEFAULT_WIDTH = 2
        // How long past the expected end of the reply to wait for it to finish playing, and the
        // most the wait may take in all.
        private const val DRAIN_MARGIN_MS = 250L
        private const val MAX_DRAIN_MS = 2000L
    }

    val audioAttributes: AudioAttributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_NOTIFICATION)
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    override fun onCreate() {
        super.onCreate()
        sInstance = this
        audioManager = getSystemService(AUDIO_SERVICE) as AudioManager
        config.eventBroadcaster.addListener(this)
    }

    override fun onEventTriggered(event: Event) {
        if (event.eventName == "audioOutputId") {
            mediaPlayer?.setPreferredDevice(AudioOutputRouter.resolvePreferredDevice(this, config))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        requestAudioFocus()
        return START_NOT_STICKY
    }

    private fun createPlayer(rate: Int, width: Int, channels: Int ): AudioTrack {
        val channels = if (channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
        val encoding = if (width == 2) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_8BIT

        val audioFormat = AudioFormat.Builder()
            .setSampleRate(rate)
            .setChannelMask(channels)
            .setEncoding(encoding)
            .build()

        return AudioTrack.Builder()
            .setAudioAttributes(audioAttributes)
            .setAudioFormat(audioFormat)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(
                AudioTrack.getMinBufferSize(
                    rate,
                    channels,
                    encoding
                )
            )
            .build()
            .apply { setPreferredDevice(AudioOutputRouter.resolvePreferredDevice(this@VoicePlayerService, config)) }
    }

    // The first playback-head notification measures track progress, not room
    // acoustics. A failed or late marker must never delay or disrupt playback.
    private fun watchFirstFrame(track: AudioTrack, turnId: Long) {
        val start = SystemClock.elapsedRealtime()
        runCatching {
            track.setPlaybackPositionUpdateListener(object : AudioTrack.OnPlaybackPositionUpdateListener {
                override fun onPeriodicNotification(source: AudioTrack) = Unit
                override fun onMarkerReached(source: AudioTrack) {
                    if (source === mediaPlayer) {
                        Timber.i("Voice first frame id=%d trackMs=%d", turnId, SystemClock.elapsedRealtime() - start)
                    }
                }
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            track.setNotificationMarkerPosition(1)
        }.onFailure { Timber.d("Voice playback marker unavailable") }
    }

    fun start(rate: Int, width: Int, channels: Int, turnId: Long? = null) {
        Timber.d("Playing voice audio")
        // Each AudioTrack holds buffer memory from a small per-process pool in AudioFlinger, so
        // a track replaced without release() leaks that memory until GC finalises it - enough
        // of them and the music player can no longer create its own track (error -12).
        releaseTrack()
        mediaPlayer = createPlayer(rate, width, channels)
        mediaPlayer?.setVolume(1.0f)
        this.rate = rate
        this.channels = channels
        this.width = width
        volume = 1f
        framesWritten = 0L
        if (turnId != null && width == 2 && channels in 1..8 && rate > 0) {
            reply = mediaPlayer?.let { it to PipLevels(rate, channels) }
        }
        mediaPlayer?.let { applyReplyVolume(it) }
        if (turnId != null) mediaPlayer?.let { watchFirstFrame(it, turnId) }

        try {
            mediaPlayer?.play()
            isReady = true
        } catch (e: Exception) {
            Timber.e("Error playing voice audio: $e")
        }
    }

    fun writeAudio(buffer: ByteArray) {
        if (!isReady) {
            Timber.w("Sending voice audio to non ready player")
            return
        }
        try {
            isPlaying = true
            // Copied before the write: it blocks until the last of the buffer is queued, by
            // which time the start of it may already have been played. 8-bit replies are not
            // copied.
            if (width == 2) {
                reply?.second?.append(buffer)
                val ahead = mediaPlayer?.let { playbackLead.aheadNanos(it, framesWritten, rate) }
                echo.push(ByteBuffer.wrap(buffer), rate, channels, EchoReference.Encoding.PCM_16, volume, ahead)
            }
            val writeResult = mediaPlayer?.write(buffer, 0, buffer.size) ?: 0
            if (writeResult < 0) {
                Timber.w("AudioTrack write failed with code $writeResult")
            } else {
                framesWritten += writeResult / (width * channels).coerceAtLeast(1)
            }
        } catch (e: Exception) {
            Timber.e("Error writing voice audio: $e")
        }
    }

    fun stop(force: Boolean) {
        Timber.d("Stopping voice audio...")
        mediaPlayer?.let { track ->
            try {
                if (force) {
                    track.pause()
                    track.flush()
                    echo.flush()
                } else {
                    awaitPlayed(track)
                    track.stop()
                }
            } catch (e: Exception) {
                Timber.w("Error stopping voice audio: ${e.message}")
            }
            // Always release, even if pause/flush/stop threw - otherwise the track (and its
            // buffer memory) is orphaned.
            releaseTrack(track)
            abandonAudioFocus()
        }
    }

    /**
     * Waits, for a bounded time, until everything written to [track] has been played. Releasing
     * the track straight after stop() drops what is still in its buffer - the last moments of
     * the reply - and Home Assistant is told the reply was played (and a follow-up question
     * starts listening) before it really has been. Done before stop(), because the play head
     * reads 0 once a track is stopped. Called off the main thread, after the last write.
     */
    private fun awaitPlayed(track: AudioTrack) {
        if (track.playState != AudioTrack.PLAYSTATE_PLAYING) return
        val written = framesWritten
        fun played() = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        val remainingMs = (written - played()).coerceAtLeast(0) * 1000 / rate.coerceAtLeast(1)
        val deadline = SystemClock.uptimeMillis() + (remainingMs + DRAIN_MARGIN_MS).coerceAtMost(MAX_DRAIN_MS)
        // Ends early if the track is stopped or replaced meanwhile (stop word, a new reply).
        while (mediaPlayer === track && played() < written && SystemClock.uptimeMillis() < deadline) {
            Thread.sleep(10)
        }
    }

    /**
     * "Reply volume by distance": plays this reply louder for someone far from the device and
     * softer for someone close, judged by the last face the camera saw. Only this reply's track is
     * changed, never a device volume: softer through the track's own volume, louder through a
     * loudness enhancer on the track. Never louder than full volume, nor than usual at night.
     */
    private fun applyReplyVolume(track: AudioTrack) {
        if (!config.replyVolumeByDistance && !config.whisperBack) return
        try {
            val now = SystemClock.elapsedRealtime()
            val byDistance = config.replyVolumeByDistance
            val faceHeight = if (byDistance) FacePresence.recentFaceHeight(now) else null
            val distance = faceHeight?.let { ReplyVolume.distanceFromFaceHeight(it) }
            val hour = LocalTime.now().hour
            // "Whisper back": softer for a wake word said softly, by its level and the face seen then.
            val wake = if (config.whisperBack) WakeVoice.recent(now) else null
            val whisper = ReplyVolume.whisperFactor(wake?.levelDb, wake?.distanceM, ReplyVolume.isNight(hour))
            // Replies play as notifications (see audioAttributes), so this is their volume.
            val max = audioManager.getStreamMaxVolume(AudioManager.STREAM_NOTIFICATION)
            val level = if (max > 0) audioManager.getStreamVolume(AudioManager.STREAM_NOTIFICATION).toFloat() / max else 0f
            val range = if (byDistance) config.replyVolumeRange / 100f else 0f
            val choice = ReplyVolume.choose(distance, range, level, hour, whisper)
            if (choice.gain < 1f) {
                track.setVolume(choice.gain)
                volume = choice.gain
            } else if (choice.gain > 1f) {
                // The echo reference stays at full scale: the enhancer's limiter keeps peaks there.
                val enhancer = LoudnessEnhancer(track.audioSessionId)
                try {
                    enhancer.setTargetGain((2000 * log10(choice.gain)).roundToInt())
                    enhancer.setEnabled(true)
                    loudness = enhancer
                } catch (e: Exception) {
                    enhancer.release()
                    throw e
                }
            }
            val seen = if (!byDistance) {
                "reply volume by distance is off"
            } else if (faceHeight != null && distance != null) {
                "face %d%% of the height, about %.1f m".format((faceHeight * 100).roundToInt(), distance)
            } else {
                "no face seen in the last ${FacePresence.MAX_AGE_MS / 1000} s"
            }
            val notes = buildList {
                if (choice.night && choice.wanted > 1f) add("night, not louder")
                if (choice.cappedAtFull) add("capped at full volume")
                if (choice.whisper < 1f && wake != null) add("whisper back x%.2f: wake word at %.1f dB, %s".format(
                    choice.whisper, wake.levelDb, wake.distanceM?.let { "about %.1f m".format(it) } ?: "nobody seen"))
            }.joinToString(", ").let { if (it.isEmpty()) "" else " ($it)" }
            Timber.i("ReplyVolume: %s, voice volume %d%%, reply at %d%% of it%s".format(
                seen, (level * 100).roundToInt(), (choice.gain * 100).roundToInt(), notes))
        } catch (e: Exception) {
            Timber.w("ReplyVolume: could not set the reply's volume: $e")
        }
    }

    // Releases [track], by default the current one. A track that is no longer current (another
    // stop already released it) is left alone so the current one is not released by mistake.
    private fun releaseTrack(track: AudioTrack? = mediaPlayer) {
        if (track == null || track !== mediaPlayer) return
        isReady = false
        isPlaying = false
        reply = null
        mediaPlayer = null
        try {
            loudness?.release()
        } catch (e: Exception) {
            Timber.w("Error releasing the reply's loudness enhancer: ${e.message}")
        }
        loudness = null
        try {
            track.release()
        } catch (e: Exception) {
            Timber.w("Error releasing voice audio track: ${e.message}")
        }
    }

    @SuppressLint("UnsafeOptInUsageError")
    fun requestAudioFocus(): Boolean {
        @SuppressLint("UnsafeOptInUsageError")
        focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(audioAttributes)
            .setAcceptsDelayedFocusGain(true)
            .setWillPauseWhenDucked(false)
            .setOnAudioFocusChangeListener { focusChange ->
                Timber.d("Voice onAudioFocusChanged: $focusChange")
                when (focusChange) {
                    AudioManager.AUDIOFOCUS_GAIN -> {
                        hasAudioFocus = true
                    }

                    AudioManager.AUDIOFOCUS_LOSS -> {
                        hasAudioFocus = false
                    }

                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                        hasAudioFocus = false
                    }

                    AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                        hasAudioFocus = false
                        mediaPlayer?.setVolume(0.2f)
                        volume = 0.2f
                    }
                }
            }
            .build()

        val result = audioManager.requestAudioFocus(focusRequest!!)

        hasAudioFocus = result == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        Timber.d("Voice requestAudioFocus: $result")
        return hasAudioFocus
    }

    @SuppressLint("UnsafeOptInUsageError")
    fun abandonAudioFocus() {
        if (hasAudioFocus) audioManager.abandonAudioFocusRequest(focusRequest!!)
        hasAudioFocus = false
        Timber.d("Voice abandonAudioFocus")
    }

    override fun onDestroy() {
        config.eventBroadcaster.removeListener(this)
        stop(true)
        abandonAudioFocus()
        sInstance = null
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

}
