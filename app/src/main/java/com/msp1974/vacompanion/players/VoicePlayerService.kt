package com.msp1974.vacompanion.players

import android.annotation.SuppressLint
import android.app.Service
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.IBinder
import android.os.SystemClock
import androidx.media3.common.util.UnstableApi
import com.msp1974.vacompanion.audio.AudioOutputRouter
import com.msp1974.vacompanion.audio.EchoReference
import com.msp1974.vacompanion.audio.PlaybackLead
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.utils.Event
import com.msp1974.vacompanion.utils.EventListener
import dagger.hilt.android.AndroidEntryPoint
import timber.log.Timber
import java.nio.ByteBuffer
import javax.inject.Inject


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

    fun start(rate: Int, width: Int, channels: Int) {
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

    // Releases [track], by default the current one. A track that is no longer current (another
    // stop already released it) is left alone so the current one is not released by mistake.
    private fun releaseTrack(track: AudioTrack? = mediaPlayer) {
        if (track == null || track !== mediaPlayer) return
        isReady = false
        isPlaying = false
        mediaPlayer = null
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
