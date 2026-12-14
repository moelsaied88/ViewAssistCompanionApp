package com.msp1974.vacompanion.audio

import android.os.Handler
import android.os.Looper
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.utils.Event
import timber.log.Timber

/**
 * Ducks this device's own playback (the music player and Sendspin) the moment its own wake word
 * is heard, and keeps it ducked until the request's pipeline has ended. The echo canceller takes
 * most of the playback out of the microphone, but not all of it; with the music down, the command
 * that follows the wake word is heard over what is left.
 *
 * The players duck on [EVENT] true and come back up on false, unless the assistant's voice still
 * holds audio focus. While [held], they also stay ducked when the voice gives focus up. Music is
 * only ever ducked here, never paused, and it comes back up on its own after [FAILSAFE_MS].
 *
 * Only a confirmed spoken wake word ([WakeDuckPolicy.isConfirmedWake]) starts a hold; the turns of the
 * conversation that follows only [refresh] it.
 */
object LocalWakeDuck {
    const val EVENT = "localWakeDuck"

    // If a release is ever missed, the music comes back up on its own after this long. Each hold
    // (a wake word, or the next turn of a conversation) starts it again.
    private const val FAILSAFE_MS = 120_000L

    private val handler by lazy { Handler(Looper.getMainLooper()) }
    private var failsafe: Runnable? = null

    @Volatile
    var held = false
        private set

    @Synchronized
    fun hold(config: APPConfig) {
        failsafe?.let { handler.removeCallbacks(it) }
        failsafe = Runnable {
            Timber.w("Wake word duck of own playback was never released, releasing it now")
            release(config)
        }.also { handler.postDelayed(it, FAILSAFE_MS) }
        if (held) return
        held = true
        Timber.d("Ducking own playback for the wake word")
        config.eventBroadcaster.notifyEvent(Event(EVENT, false, true))
    }

    /** Restarts the failsafe of a hold that is already on; does nothing (no duck) otherwise. */
    @Synchronized
    fun refresh(config: APPConfig) {
        if (held) hold(config)
    }

    @Synchronized
    fun release(config: APPConfig) {
        failsafe?.let { handler.removeCallbacks(it) }
        failsafe = null
        if (!held) return
        held = false
        Timber.d("Releasing the wake word duck of own playback")
        config.eventBroadcaster.notifyEvent(Event(EVENT, true, false))
    }
}
