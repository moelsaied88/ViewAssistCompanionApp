package com.msp1974.vacompanion.audio

import timber.log.Timber
import kotlin.math.log10

/**
 * The neural echo canceller's place in the microphone path: LocalVQE's GTCRN-AEC model (through
 * [model]), fed by a [HopAdapter], with what it needs around it to be safe to leave on.
 *
 * - It only runs while the reference has audio in it, and for [TAIL_FRAMES] (1.5 s) after, for
 *   the room's reverberation. Between sounds the model keeps its state, so it doesn't have to
 *   adapt again from scratch. The output is always [HopAdapter.LATENCY] (30 ms) late, running or
 *   not.
 * - A residual gate turns down what is left after it when that is both far below the microphone
 *   and quiet, so that the gain control after it doesn't bring the leftovers back up. Anything
 *   loud keeps it open for [GATE_HOLD_FRAMES].
 * - It checks how much it takes out over each [WINDOW_FRAMES] (3 s) of playback. When it does
 *   little (its best quarter of frames under [GOOD_REMOVAL_DB]) and what is left stays well above
 *   the room's own level, for [BAD_WINDOWS] windows in a row, it gives up ([fellBack]), as it also
 *   does on any error from the model. The stage then uses WebRTC's echo canceller instead.
 *
 * One thread: the microphone's.
 */
class NeuralEchoCanceller(
    private val model: HopAdapter.Model,
    private val closeModel: () -> Unit,
    private val describeError: () -> String = { "" },
    // The calling thread's CPU time, in nanoseconds.
    private val cpuNanos: () -> Long = { 0L },
    private val canary: CrashCanary? = null,
) : AutoCloseable {

    /** Counts runs that ended with the process dying while the model ran, per app version. */
    interface CrashCanary {
        /** Marks that the model is about to run. */
        fun arm()

        /** Clears the mark once the model has run long enough to be trusted, or is closed. */
        fun disarm()
    }

    private val adapter = HopAdapter(FRAME, HOP)
    private val raw = ShortArray(FRAME)

    private var tail = 0
    // Whether each of the last frames went in with the model on and the reference audible, so the
    // frame coming out (HopAdapter.LATENCY later) can be judged by what went in.
    private val ranHistory = BooleanArray(DELAY_FRAMES + 1)
    private val audibleHistory = BooleanArray(DELAY_FRAMES + 1)
    private var historyAt = 0
    private var gateHold = 0

    /** Why it gave up, once it has ([fellBack]). */
    var fallbackReason: String? = null
        private set
    val fellBack: Boolean get() = fallbackReason != null

    // Removal per playback frame for the current window, and the run of bad windows.
    private val removedDb = FloatArray(WINDOW_FRAMES)
    private val outDb = FloatArray(WINDOW_FRAMES)
    private var windowFill = 0
    private var badWindows = 0
    private var roomPower = -1.0
    private var roomDb = Float.NaN

    // CPU and wall time per model hop, for the stats line.
    private val hopCpu = LongArray(MAX_TIMED_HOPS)
    private var hopsTimed = 0
    private var hopWallTotal = 0L
    private var hopsTotal = 0L
    private var armed = false
    private var trusted = false

    private val timedModel = HopAdapter.Model { mic, ref, out ->
        if (!armed && canary != null) {
            armed = true
            runCatching { canary?.arm() }
        }
        val cpu0 = cpuNanos()
        val wall0 = System.nanoTime()
        val rc = model.process(mic, ref, out)
        val wall = System.nanoTime() - wall0
        val cpu = cpuNanos() - cpu0
        if (hopsTimed < hopCpu.size) hopCpu[hopsTimed++] = if (cpu > 0) cpu else wall
        hopWallTotal += wall
        hopsTotal++
        if (!trusted && canary != null && hopsTotal >= TRUSTED_HOPS) {
            trusted = true
            runCatching { canary?.disarm() }
        }
        rc
    }

    /**
     * Processes one [FRAME]-sample frame of microphone ([mic] from [micOff]) with its aligned
     * reference ([ref] from [refOff]) into [out] from [outOff], [HopAdapter.LATENCY] later.
     * [refAudible] is whether that reference frame has audio in it.
     */
    fun process(mic: ShortArray, micOff: Int, ref: ShortArray, refOff: Int, refAudible: Boolean, out: ShortArray, outOff: Int) {
        tail = if (refAudible) TAIL_FRAMES else (tail - 1).coerceAtLeast(0)
        val run = tail > 0 && !fellBack
        val rc = adapter.process(mic, micOff, ref, refOff, if (run) timedModel else null, out, outOff, raw, 0)
        if (rc != 0) giveUp("the model returned $rc ${describeError()}".trim())

        historyAt = (historyAt + 1) % ranHistory.size
        ranHistory[historyAt] = run
        audibleHistory[historyAt] = refAudible
        // The flags for the frame coming out now.
        val then = (historyAt + 1) % ranHistory.size
        val ran = ranHistory[then]
        val audible = audibleHistory[then]

        val rawPower = power(raw, 0)
        var outPower = power(out, outOff)
        if (ran) {
            if (outPower > GATE_OPEN_POWER) gateHold = GATE_HOLD_FRAMES
            if (gateHold > 0) {
                gateHold--
            } else if (outPower < GATE_RATIO * rawPower && outPower < GATE_QUIET_POWER) {
                for (i in 0 until FRAME) out[outOff + i] = (out[outOff + i] * GATE_GAIN).toInt().toShort()
                outPower *= GATE_GAIN * GATE_GAIN
            }
        } else {
            gateHold = 0
        }

        if (!ran && !audible && tail == 0 && rawPower > 0.0) {
            // Nothing playing: the room's own level, slowly. Digital silence (a microphone not
            // started yet) isn't the room.
            roomPower = if (roomPower < 0.0) rawPower else roomPower + ROOM_SMOOTHING * (rawPower - roomPower)
            roomDb = db(roomPower)
        }
        if (ran && audible && rawPower > MIN_JUDGED_POWER && !fellBack) judge(rawPower, outPower)
    }

    private fun judge(rawPower: Double, outPower: Double) {
        removedDb[windowFill] = db(rawPower) - db(outPower)
        outDb[windowFill] = db(outPower)
        windowFill++
        if (windowFill < WINDOW_FRAMES) return
        windowFill = 0
        val best = percentile(removedDb, 0.75)
        val left = percentile(outDb, 0.5)
        val nearRoom = !roomDb.isNaN() && left <= roomDb + ROOM_MARGIN_DB
        if (best >= GOOD_REMOVAL_DB || nearRoom) {
            badWindows = 0
            return
        }
        badWindows++
        Timber.d("NeuralAEC: weak 3 s of playback ($badWindows/$BAD_WINDOWS): best quarter removed %.1f dB, %.1f dBFS left, room %.1f dBFS".format(best, left, roomDb))
        if (badWindows >= BAD_WINDOWS) {
            giveUp("it removed little echo: best quarter %.1f dB, %.1f dBFS left against a room level of %.1f dBFS".format(best, left, roomDb))
        }
    }

    /** Stops using the model for good, logging [reason] once. */
    fun giveUp(reason: String) {
        if (fellBack) return
        fallbackReason = reason
        Timber.w("NeuralAEC: falling back to WebRTC's echo canceller: $reason")
    }

    /** The CPU time per model hop since the last call (average and 95th percentile, ms), and the wall time average. */
    fun takeTimings(): Timings? {
        if (hopsTimed == 0) return null
        val sorted = hopCpu.copyOf(hopsTimed).also { it.sort() }
        val t = Timings(
            hops = hopsTimed,
            avgCpuMs = sorted.average() / 1e6,
            p95CpuMs = sorted[((hopsTimed - 1) * 95) / 100] / 1e6,
        )
        hopsTimed = 0
        return t
    }

    class Timings(val hops: Int, val avgCpuMs: Double, val p95CpuMs: Double)

    override fun close() {
        // Closed normally: the model didn't take the app down.
        if (armed && !trusted && canary != null) {
            trusted = true
            runCatching { canary?.disarm() }
        }
        runCatching { closeModel() }.onFailure { Timber.w(it, "NeuralAEC: error releasing the model") }
    }

    companion object {
        const val FRAME = 160
        const val HOP = 256
        private const val DELAY_FRAMES = HopAdapter.LATENCY / FRAME

        const val TAIL_FRAMES = 150
        const val WINDOW_FRAMES = 300
        const val BAD_WINDOWS = 3
        const val GOOD_REMOVAL_DB = 6f
        private const val ROOM_MARGIN_DB = 3f
        private const val ROOM_SMOOTHING = 0.02
        private const val TRUSTED_HOPS = 500L
        private const val MAX_TIMED_HOPS = 4_096

        // Mean power per sample: -60 dBFS is 1074, -45 dBFS 34 000, -40 dBFS 107 000.
        private const val MIN_JUDGED_POWER = 1_074.0
        private const val GATE_QUIET_POWER = 34_000.0
        private const val GATE_OPEN_POWER = 107_000.0
        private const val GATE_RATIO = 0.04 // -14 dB
        private const val GATE_GAIN = 0.0316f // -30 dB
        const val GATE_HOLD_FRAMES = 20

        private const val FULL_SCALE_POWER = 32768.0 * 32768.0

        fun power(x: ShortArray, off: Int, n: Int = FRAME): Double {
            var s = 0.0
            for (i in off until off + n) s += x[i].toDouble() * x[i]
            return s / n
        }

        fun db(power: Double): Float = (10 * log10(power / FULL_SCALE_POWER + 1e-12)).toFloat()

        private fun percentile(values: FloatArray, p: Double): Float {
            val sorted = values.copyOf().also { it.sort() }
            return sorted[((sorted.size - 1) * p).toInt()]
        }
    }
}
