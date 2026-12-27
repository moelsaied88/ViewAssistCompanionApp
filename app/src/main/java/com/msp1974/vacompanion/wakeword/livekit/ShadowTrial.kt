package com.msp1974.vacompanion.wakeword.livekit

import android.content.Context
import android.os.Build
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Log
import com.msp1974.vacompanion.BuildConfig
import com.msp1974.vacompanion.settings.APPConfig
import com.msp1974.vacompanion.wakeword.WakeWordEngineModel
import com.msp1974.vacompanion.wakeword.models.WakeWordWithId
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.locks.LockSupport

/** Bounded local observation. Never deliver a result to a wake handler. */
internal class ShadowTrial private constructor(
    private val context: Context,
    private val config: APPConfig,
    private val primary: WakeWordWithId,
    private val production: () -> Health,
    private val playing: () -> Boolean,
    private val muted: () -> Boolean,
) : AutoCloseable {
    private lateinit var pipe: ShadowBuffer
    @Volatile private var ready = false
    private var worker: Thread? = null
    data class Health(val cooldowns: Long, val gaps: Long, val slow: Long,
                      val drops: Long, val healthy: Boolean)
    private lateinit var initial: Health
    @Volatile private var measuring = false
    @Volatile private var primaryAt = 0L
    @Volatile private var primaryMax = 0L

    // Called only from the confirmed local action. Registration allocates no
    // buffers, starts no thread, and never consumes the single-use marker.
    private fun launch() {
        val began = SystemClock.elapsedRealtime()
        pipe = ShadowBuffer()
        worker = Thread({
            try {
                observe(began)
            } catch (_: Throwable) {
                ready = false
                pipe.destroy()
            } finally {
                synchronized(Companion) {
                    status.value = State.FINISHED
                }
            }
        }, "WakeComparison").apply { isDaemon = true }
        primaryAt = began
        measuring = true
        worker!!.start()
    }

    private fun healthy() = production() == initial

    // Called only after an actual primary inference. Stop on the first interval
    // over 1.5 times the 80 ms step, including during shadow model construction.
    fun primaryStep() {
        if (!measuring) return
        val now = SystemClock.elapsedRealtime()
        val interval = now - primaryAt
        primaryMax = maxOf(primaryMax, interval)
        primaryAt = now
        if (interval > MAX_INTERVAL) {
            pipe.stop("primary")
            LockSupport.unpark(worker)
        }
    }

    private fun blocked() = muted() || config.isMuted || config.recordingWakewordEnabled

    fun offer(frame: ShortArray) {
        if (!ready) return
        try {
            if (blocked()) return close()
            if (!healthy()) {
                pipe.stop("production")
                LockSupport.unpark(worker)
                return
            }
            pipe.offer(frame, SystemClock.elapsedRealtime(), config.detectionThreshold, playing())
            LockSupport.unpark(worker)
        } catch (_: Throwable) {
            close()
        }
    }

    override fun close() {
        synchronized(Companion) {
            if (bound === this) {
                bound = null
                if (!used) status.value = State.UNAVAILABLE
            }
            measuring = false
            ready = false
            worker?.let {
                pipe.stop("ended")
                LockSupport.unpark(it)
            }
        }
    }

    private fun safe(): Boolean {
        if (blocked() || !healthy()) return false
        if (Build.VERSION.SDK_INT < 29) return true
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        return power.currentThermalStatus < PowerManager.THERMAL_STATUS_MODERATE
    }

    private fun observe(began: Long) {
        val bins = ShadowBins()
        val frame = ShortArray(1280)
        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND)
            if (!safe() || pipe.stopped != null) return
            // An empty, private marker prevents a process restart extending the trial.
            if (!File(context.noBackupFilesDir, "wake-test-" + BuildConfig.SOURCE_COMMIT)
                    .createNewFile()) return
            val end = began + 600_000L
            if (pipe.stopped != null || !safe() || SystemClock.elapsedRealtime() >= end) return
            fun find(engine: WakeWordEngineModel): WakeWordWithId =
                requireNotNull(config.availableWakeWords?.get(engine.toString())
                    ?.firstOrNull { it.id == "hey_jarvis" })
            val setup = SystemClock.elapsedRealtime()
            ShadowModels(context.assets, primary, find(WakeWordEngineModel.OPENWAKEWORD),
                find(WakeWordEngineModel.MICROWAKEWORD)).use { models ->
                var last = SystemClock.elapsedRealtime()
                if (pipe.stopped != null || !safe() || last >= end) return
                if (last - setup > 3000L) return pipe.stop("startup")
                synchronized(Companion) {
                    if (pipe.stopped != null || bound !== this) return
                    ready = true
                    status.value = State.RUNNING
                }
                while (pipe.stopped == null) {
                    val now = SystemClock.elapsedRealtime()
                    if (now >= end) return pipe.stop("time")
                    if (now - primaryAt > MAX_INTERVAL) return pipe.stop("primary")
                    if (now - last > 230L) return pipe.stop("gap")
                    if (!healthy()) return pipe.stop("production")
                    if (blocked()) return pipe.stop("mute")
                    if (!pipe.take(frame, SystemClock::elapsedRealtime)) {
                        LockSupport.parkNanos(40_000_000L)
                        continue
                    }
                    if (bins.steps % 12 == 0 && !safe()) return pipe.stop("guard")
                    if (pipe.stopped != null) return
                    if (blocked()) return pipe.stop("mute")
                    if (!healthy()) return pipe.stop("production")
                    val scores = models.score(frame)
                    frame.fill(0)
                    if (pipe.stopped != null) return
                    if (blocked()) return pipe.stop("mute")
                    if (!healthy()) return pipe.stop("production")
                    val finish = SystemClock.elapsedRealtime()
                    if (finish >= end) return pipe.stop("time")
                    if (finish - primaryAt > MAX_INTERVAL) return pipe.stop("primary")
                    val row = bins.step(scores, pipe.cutoff, finish - now, pipe.playing)
                    if (row == "overrun") return pipe.stop(row)
                    if (row != null && pipe.stopped == null && !blocked() && healthy()) Log.i(TAG, row)
                    last = now
                }
            }
        } catch (_: Throwable) {
            pipe.stop("unavailable")
        } finally {
            measuring = false
            ready = false
            frame.fill(0)
            pipe.destroy()
            val final = production()
            val peak = if (pipe.stopped == "primary")
                maxOf(primaryMax, SystemClock.elapsedRealtime() - primaryAt) else primaryMax
            Log.i(TAG, "stop=${pipe.stopped} steps=${bins.steps}" +
                " cooldowns=${final.cooldowns - initial.cooldowns} gaps=${final.gaps - initial.gaps}" +
                " slow=${final.slow - initial.slow} drops=${final.drops - initial.drops}" +
                " primaryStretches=${if (peak > MAX_INTERVAL) 1 else 0} primaryMaxMs=$peak")
        }
    }

    enum class State { UNAVAILABLE, WAIT, AVAILABLE, STARTING, RUNNING, FINISHED }

    companion object {
        private const val MAX_INTERVAL = 120L
        private const val TAG = "WakeComparison"
        private val status = MutableStateFlow(State.UNAVAILABLE)
        val state = status.asStateFlow()
        private var bound: ShadowTrial? = null
        private var used = false

        @Synchronized fun register(context: Context, config: APPConfig, primary: WakeWordWithId?,
                                   production: () -> Health, playing: () -> Boolean,
                                   muted: () -> Boolean): ShadowTrial? {
            if (!BuildConfig.TEST_BUILD || !BuildConfig.MODEL_SHADOW ||
                BuildConfig.JARVIS_RUN.isNotEmpty() || BuildConfig.SOURCE_COMMIT.length != 40 ||
                primary?.id != "hey_jarvis" || used || bound != null) return null
            return ShadowTrial(context.applicationContext, config, primary, production, playing, muted).also {
                bound = it
                status.value = State.AVAILABLE
            }
        }

        @Synchronized fun startAttended() {
            val trial = bound ?: return
            if (used) return
            try {
                trial.initial = trial.production()
                if (!trial.initial.healthy || trial.blocked() || !trial.safe()) {
                    status.value = State.WAIT
                    return
                }
                used = true
                status.value = State.STARTING
                trial.launch()
            } catch (_: Throwable) {
                trial.measuring = false
                status.value = if (used) State.FINISHED else State.WAIT
            }
        }

        @Synchronized fun stopAttended() {
            if (used) bound?.close()
        }
    }
}
