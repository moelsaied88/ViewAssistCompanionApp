package com.msp1974.vacompanion.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.device.DeviceManager
import com.msp1974.vacompanion.utils.Permissions
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.takeWhile
import kotlinx.coroutines.flow.collect
import android.os.SystemClock
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import timber.log.Timber
import kotlin.time.Duration.Companion.milliseconds

internal class RecorderLost : IllegalStateException("Android recorder lost")
private class CaptureBoundary : IllegalStateException("New microphone session")

/**
 * The single owner of the microphone. [audio] is a hot flow of 16-bit PCM frames that any number
 * of subscribers (the wake word engine, an audio pipeline that is listening) can collect at once.
 *
 * The microphone is only open while there is at least one subscriber: it opens when the first
 * one subscribes and is released as soon as the last one leaves. It does not open at all if
 * RECORD_AUDIO has not been granted - subscribers then simply receive nothing.
 *
 * A subscriber that cannot keep up loses its oldest frames rather than stalling the microphone
 * for everyone else.
 */
class MicrophoneAudioStream(
    private val context: Context,
    private val deviceManager: DeviceManager,
    scope: CoroutineScope,
    private val listeningForCommand: () -> Boolean = { false },
) {
    /** How loud the microphone has been lately, measured on the raw signal before any processing. */
    val level = MicLevelMonitor()

    /** How loud what the microphone hands on has been lately: after WebRTC and the mic gain setting. */
    val outputLevel = MicLevelMonitor()
    internal val musicEcho = MusicEcho()
    internal val replyEvidence = ReplyEvidence()
    internal var replyTurn: () -> Long? = { null }

    /** Turns the microphone right down while a sound the device plays itself (the wake sound) is heard. */
    val suppressor = MicSuppressor()

    private val epoch = AtomicLong()
    internal val generation: Long get() = epoch.get()
    private val repairs = RecorderBudget()
    internal class Block(val epoch: Long, val samples: ShortArray?)
    private val stopped = MutableStateFlow(false)
    internal val exhausted: StateFlow<Boolean> get() = stopped
    @Volatile internal var onRecorderLost: (Long) -> Unit = {}
    private class Mute(val value: Boolean)
    private val mute = MutableStateFlow(Mute(false))

    internal fun setMuted(value: Boolean) {
        mute.value = Mute(value)
    }

    private fun reportLoss() {
        android.util.Log.w("PortalCapture", "dead=$generation exhausted=${if (stopped.value) 1 else 0}")
    }

    private fun invalidate() {
        val next = epoch.incrementAndGet()
        val now = SystemClock.elapsedRealtime()
        repairs.lost(now)
        stopped.value = repairs.blocked(now)
        reportLoss()
        try {
            onRecorderLost(next)
        } catch (fault: Exception) {
            Timber.w(fault, "Failed to finish interrupted capture")
        }
    }

    // Keep buffer directly before shareIn, preserving the drop-oldest policy.
    private val frames: SharedFlow<Block> = capture()
        .retryWhen { cause, attempt ->
            if (cause is RecorderLost || cause is CancellationException || attempt >= MAX_RESTARTS) {
                false
            } else {
                Timber.e(cause, "Microphone failed, restarting (attempt ${attempt + 1}/$MAX_RESTARTS)")
                delay(RESTART_DELAY_MS.milliseconds)
                true
            }
        }
        .retryWhen { cause, _ ->
            if (cause !is RecorderLost) return@retryWhen false
            // Release completed before retry. Keep the owner subscribed even during cooldown.
            emit(Block(generation, null))
            true
        }
        .catch { Timber.e(it, "Microphone failed, giving up until the next subscriber") }
        .buffer(BUFFER_FRAMES, BufferOverflow.DROP_OLDEST)
        .shareIn(scope, SharingStarted.WhileSubscribed(), replay = 0)

    // Every block has an epoch so a slow collector that missed the boundary
    // in the drop-oldest queue still cannot combine two sessions.
    val audio: Flow<ShortArray> get() = turn(epoch.get())

    private fun turn(start: Long) = flow {
        frames.onSubscription {
            // Close the race where the loss marker passed before this listener attached.
            if (generation != start) emit(Block(generation, null))
        }.takeWhile { it.epoch == start && it.samples != null && generation == start }
            .collect { emit(it.samples!!) }
    }

    internal fun wakeAudio(expected: Long): Flow<ShortArray> = flow {
        turn(expected).collect { emit(it) }
        throw CaptureBoundary()
    }

    // Bind input and output before any provider buffers or inference dispatcher handoff.
    internal fun <T> detect(factory: (Long) -> Flow<T>): Flow<Pair<Long, T>> = flow {
        val origin = generation
        factory(origin).collect { result -> emit(origin to result) }
    }.retryWhen { cause, _ -> cause is CaptureBoundary }

    internal val preRollAudio: Flow<Block> get() = frames

    // Reading is blocking and cannot be interrupted, so it runs in its own coroutine and the
    // microphone is released from here, on cancellation, rather than by the read loop noticing it
    // was cancelled - releasing the AudioRecord is what unblocks a read that is in flight.
    @SuppressLint("MissingPermission")
    private fun capture(): Flow<Block> = channelFlow {
        val session = epoch.get()
        if (session > 0) {
            launch(Dispatchers.IO) {
                while (isActive) {
                    delay(15_000L)
                    reportLoss()
                }
            }
            while (true) {
                val wait = repairs.waitMs(SystemClock.elapsedRealtime())
                if (wait <= 0) break
                delay(wait)
            }
            // Wait for the app's mute event, even if pre-roll never unsubscribes.
            // Cancellation of the last subscriber cancels both waits.
            mute.first { !it.value && !deviceManager.config.isMuted }
        }
        if (!Permissions(context, deviceManager).hasPermission(Manifest.permission.RECORD_AUDIO)) {
            Timber.w("Microphone not opened - RECORD_AUDIO permission not granted")
            return@channelFlow
        }
        if (BuildConfig.TEST_BUILD && BuildConfig.ARRAY_TRIAL) {
            withContext(Dispatchers.IO) {
                MicArrayTrial.runOnce(context, deviceManager.config) { isActive }
            }
        }
        level.reset()
        outputLevel.reset()
        musicEcho.reset()
        val microphone = MicrophoneInput(context, deviceManager, suppressor, level, outputLevel)
        if (BuildConfig.TEST_BUILD) {
            microphone.health = CaptureHealth(SystemClock.elapsedRealtime())
            replyEvidence.reset()
            microphone.replyTurn = replyTurn
            microphone.replyEvidence = replyEvidence
            microphone.musicEcho = musicEcho
            microphone.listeningForCommand = listeningForCommand
        }
        try {
            withContext(Dispatchers.IO) {
                if (session > 0) {
                    mute.first { !it.value && !deviceManager.config.isMuted }
                    repairs.opening(SystemClock.elapsedRealtime())
                }
                microphone.start()
            }
            Timber.d("Microphone opened")
            if (BuildConfig.TEST_BUILD) launch(Dispatchers.IO) {
                while (isActive) {
                    delay(15_000L)
                    val policy = microphone.policySilenced()
                    microphone.health?.let { counters ->
                        android.util.Log.i("PortalCapture", counters.summary(
                            SystemClock.elapsedRealtime(), policy, deviceManager.config.isMuted))
                    }
                }
            }
            launch(AudioThreads.capture) {
                while (isActive) {
                    val cueClock = if (BuildConfig.ATTENDED_WAKE)
                        com.msp1974.vacompanion.satellite.AttendedWake.clock() else null
                    val readAt = if (cueClock != null) SystemClock.elapsedRealtime() else 0L
                    val frame = try {
                        microphone.readShort()
                    } catch (loss: RecorderLost) {
                        // Invalidate before cleanup or any later packet. A turn can be
                        // waiting for the server and never request another frame.
                        if (isActive) invalidate()
                        throw loss
                    }
                    if (frame.isNotEmpty()) cueClock?.offer(frame, readAt)
                    if (frame.isEmpty()) delay(EMPTY_READ_DELAY_MS.milliseconds)
                    else if (trySend(Block(session, frame)).isSuccess) {
                        if (stopped.value) {
                            stopped.value = false
                            reportLoss()
                        }
                        microphone.health?.offered(SystemClock.elapsedRealtime())
                    }
                }
            }
            awaitCancellation()
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                Timber.d("Microphone closing")
                microphone.close()
                microphone.health?.let { counters ->
                    android.util.Log.i("PortalCapture", "closed " + counters.summary(
                        SystemClock.elapsedRealtime(), null, deviceManager.config.isMuted))
                }
                replyEvidence.reset()
                musicEcho.reset()
                Timber.d("Microphone closed")
            }
        }
    }

    private companion object {
        const val BUFFER_FRAMES = 16
        const val MAX_RESTARTS = 5L
        const val RESTART_DELAY_MS = 1000L
        const val EMPTY_READ_DELAY_MS = 10L
    }
}
