package com.msp1974.vacompanion.audio

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Lines the echo reference up with the echo in the microphone signal, so that the echo
 * cancellers after it get each reference sample just before its echo.
 *
 * The reference arrives already placed by timestamps ([EchoReference]) and read [leadSamples]
 * further on than the capture, so the echo normally comes [leadSamples] after it. What is left -
 * an output or input latency the timestamps don't cover, a player that can't tell when its audio
 * is heard - is measured here by cross-correlating the two over the last [MAX_DELAY_SAMPLES]
 * (400 ms) of reference: GCC-PHAT on both signals brought down to 8 kHz, averaged over a few
 * seconds of playback, every [HOP_8K] samples (128 ms).
 *
 * A new delay is only taken once two estimates in a row agree and the correlation peak stands well
 * clear of the rest ([confidence] at least [CONFIDENCE_THRESHOLD]); until then the delay the
 * timestamps give is used. It is applied [MARGIN_SAMPLES] short, so the reference leads its echo
 * slightly, which an adaptive filter needs.
 *
 * Pure Kotlin, one thread: the microphone's.
 */
class EchoAligner(private val leadSamples: Int = DEFAULT_LEAD_SAMPLES) {

    // 16 kHz reference history, enough for the longest delay plus a frame.
    private val refRing = ShortArray(RING_16K)
    private var written = 0L

    // 8 kHz copies for the estimate, and the decimators' last input sample.
    private val mic8 = FloatArray(RING_8K)
    private val ref8 = FloatArray(RING_8K)
    private var written8 = 0L
    private var micLast = 0f
    private var refLast = 0f
    private var sinceEstimate = 0

    // The averaged, phase-only cross spectrum, and FFT work space.
    private val accRe = FloatArray(FFT_SIZE)
    private val accIm = FloatArray(FFT_SIZE)
    private val re = FloatArray(FFT_SIZE)
    private val im = FloatArray(FFT_SIZE)
    private val fft = Fft(FFT_SIZE)
    private val window = FloatArray(BLOCK_8K) { (0.5 - 0.5 * cos(2.0 * PI * it / BLOCK_8K)).toFloat() }
    private var accumulated = 0
    private var inactive = 0

    private var candidate = -1
    private var agreeing = 0

    /** The delay applied to the reference now, in 16 kHz samples. */
    var delaySamples: Int = (leadSamples - MARGIN_SAMPLES).coerceIn(0, MAX_DELAY_SAMPLES)
        private set

    /** The latest estimate of the delay to the echo (before the margin), or -1 if none yet. */
    var estimateSamples: Int = -1
        private set

    /** How far the latest correlation peak stands above the average: 0 when there was none. */
    var confidence: Float = 0f
        private set

    /** How many times the applied delay has changed. */
    var changes: Int = 0
        private set

    /** Estimates made with enough playback to go on. */
    var estimates: Int = 0
        private set

    /**
     * Takes [n] samples each of microphone ([mic] from [micOff]) and reference ([ref] from
     * [refOff]), the reference read as described above, and writes the aligned reference for those
     * microphone samples to [out] from [outOff].
     */
    fun process(mic: ShortArray, micOff: Int, ref: ShortArray, refOff: Int, out: ShortArray, outOff: Int, n: Int) {
        for (i in 0 until n) refRing[((written + i) and RING_16K_MASK).toInt()] = ref[refOff + i]
        written += n
        val d = delaySamples
        for (i in 0 until n) {
            out[outOff + i] = refRing[((written - n + i - d) and RING_16K_MASK).toInt()]
        }
        // Down to 8 kHz with a [1 2 1]/4 low-pass, centred on the even samples.
        var i = 0
        while (i + 1 < n) {
            val m0 = mic[micOff + i].toFloat()
            val m1 = mic[micOff + i + 1].toFloat()
            val r0 = ref[refOff + i].toFloat()
            val r1 = ref[refOff + i + 1].toFloat()
            val at = (written8 and RING_8K_MASK).toInt()
            mic8[at] = (micLast + 2f * m0 + m1) * 0.25f
            ref8[at] = (refLast + 2f * r0 + r1) * 0.25f
            micLast = m1
            refLast = r1
            written8++
            i += 2
        }
        sinceEstimate += n / 2
        if (sinceEstimate >= HOP_8K && written8 >= BLOCK_8K + MAX_LAG_8K) {
            sinceEstimate = 0
            estimate()
        }
    }

    private fun estimate() {
        // The last BLOCK_8K microphone samples, windowed, and the reference from MAX_LAG_8K before
        // them to their end, in one complex FFT (microphone real, reference imaginary).
        re.fill(0f)
        im.fill(0f)
        val micStart = written8 - BLOCK_8K
        val refStart = micStart - MAX_LAG_8K
        var micEnergy = 0.0
        var refEnergy = 0.0
        for (k in 0 until BLOCK_8K) {
            val v = mic8[((micStart + k) and RING_8K_MASK).toInt()]
            micEnergy += v * v
            re[k] = v * window[k]
        }
        val refLen = BLOCK_8K + MAX_LAG_8K
        for (k in 0 until refLen) {
            val v = ref8[((refStart + k) and RING_8K_MASK).toInt()]
            refEnergy += v * v
            im[k] = v
        }
        // Nothing playing, or a silent microphone: nothing to learn from.
        if (refEnergy / refLen < MIN_REF_POWER || micEnergy / BLOCK_8K < MIN_MIC_POWER) {
            // Two agreeing peaks must come from the same playback interval.
            // After a pause keep the applied alignment but relearn the path
            // without averaging in a previous player or Bluetooth route.
            agreeing = 0
            candidate = -1
            if (++inactive == 8) {
                accRe.fill(0f)
                accIm.fill(0f)
                accumulated = 0
                confidence = 0f
                estimateSamples = -1
            }
            return
        }
        inactive = 0

        fft.transform(re, im)
        // Split into the two spectra and form the phase-only cross spectrum conj(M) R.
        for (k in 0..FFT_SIZE / 2) {
            val nk = (FFT_SIZE - k) and (FFT_SIZE - 1)
            val zr = re[k]; val zi = im[k]; val wr = re[nk]; val wi = im[nk]
            val mr = (zr + wr) * 0.5f; val mi = (zi - wi) * 0.5f
            val rr = (zi + wi) * 0.5f; val ri = (wr - zr) * 0.5f
            var gr = mr * rr + mi * ri
            var gi = mr * ri - mi * rr
            val mag = sqrt(gr * gr + gi * gi)
            if (mag > 1e-9f) { gr /= mag; gi /= mag } else { gr = 0f; gi = 0f }
            accRe[k] = FORGET * accRe[k] + gr
            accIm[k] = FORGET * accIm[k] + gi
            if (k != 0 && k != FFT_SIZE / 2) {
                accRe[FFT_SIZE - k] = accRe[k]
                accIm[FFT_SIZE - k] = -accIm[k]
            }
        }
        accumulated++
        estimates++
        if (accumulated < MIN_BLOCKS) return

        // Back to a correlation: the inverse FFT's real part, through the forward FFT of the
        // conjugate.
        for (k in 0 until FFT_SIZE) { re[k] = accRe[k]; im[k] = -accIm[k] }
        fft.transform(re, im)
        var peakAt = 0
        var peak = 0f
        var sum = 0.0
        for (j in 0..MAX_LAG_8K) {
            val v = abs(re[j])
            sum += v
            if (v > peak) { peak = v; peakAt = j }
        }
        val mean = (sum / (MAX_LAG_8K + 1)).toFloat()
        confidence = if (mean > 0f) peak / mean else 0f
        // A parabola through the peak and its neighbours for the fraction of an 8 kHz sample.
        var frac = 0f
        if (peakAt in 1 until MAX_LAG_8K) {
            val a = abs(re[peakAt - 1]); val c = abs(re[peakAt + 1])
            val den = a - 2f * peak + c
            if (den < 0f) frac = (0.5f * (a - c) / den).coerceIn(-0.5f, 0.5f)
        }
        val delay8 = MAX_LAG_8K - (peakAt + frac)
        estimateSamples = (delay8 * 2f).toInt().coerceIn(0, MAX_DELAY_SAMPLES)
        if (confidence < CONFIDENCE_THRESHOLD) {
            agreeing = 0
            return
        }
        if (candidate >= 0 && abs(estimateSamples - candidate) <= AGREE_SAMPLES) {
            agreeing++
        } else {
            candidate = estimateSamples
            agreeing = 1
        }
        if (agreeing >= AGREEMENTS) {
            val next = (estimateSamples - MARGIN_SAMPLES).coerceIn(0, MAX_DELAY_SAMPLES)
            if (abs(next - delaySamples) > AGREE_SAMPLES) {
                delaySamples = next
                changes++
            }
        }
    }

    /** An in-place radix-2 complex FFT of a fixed power-of-two size. */
    internal class Fft(private val n: Int) {
        private val cosTable = FloatArray(n / 2) { cos(2.0 * PI * it / n).toFloat() }
        private val sinTable = FloatArray(n / 2) { (-sin(2.0 * PI * it / n)).toFloat() }
        private val reverse = IntArray(n)

        init {
            require(n >= 2 && n and (n - 1) == 0)
            val bits = Integer.numberOfTrailingZeros(n)
            for (i in 0 until n) reverse[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun transform(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) {
                val j = reverse[i]
                if (j > i) {
                    var t = re[i]; re[i] = re[j]; re[j] = t
                    t = im[i]; im[i] = im[j]; im[j] = t
                }
            }
            var size = 2
            while (size <= n) {
                val half = size / 2
                val step = n / size
                var start = 0
                while (start < n) {
                    var t = 0
                    for (k in start until start + half) {
                        val wr = cosTable[t]; val wi = sinTable[t]
                        val l = k + half
                        val xr = re[l] * wr - im[l] * wi
                        val xi = re[l] * wi + im[l] * wr
                        re[l] = re[k] - xr; im[l] = im[k] - xi
                        re[k] += xr; im[k] += xi
                        t += step
                    }
                    start += size
                }
                size *= 2
            }
        }
    }

    companion object {
        /** The longest delay looked for and applied: 400 ms at 16 kHz. */
        const val MAX_DELAY_SAMPLES = 6_400

        /** How far ahead of the capture the reference is read by default (40 ms). */
        const val DEFAULT_LEAD_SAMPLES = 640

        /** How much earlier than its echo the reference is placed (4 ms). */
        const val MARGIN_SAMPLES = 64

        /** The least confidence at which an estimate is believed. */
        const val CONFIDENCE_THRESHOLD = 8f

        private const val MAX_LAG_8K = MAX_DELAY_SAMPLES / 2
        private const val BLOCK_8K = 2_048
        private const val HOP_8K = 1_024
        private const val FFT_SIZE = 8_192
        private const val RING_8K = 8_192
        private const val RING_8K_MASK = RING_8K - 1L
        private const val RING_16K = 16_384
        private const val RING_16K_MASK = RING_16K - 1L

        // About 1.5 s of 128 ms blocks of memory.
        private const val FORGET = 0.92f
        private const val MIN_BLOCKS = 3
        private const val AGREEMENTS = 2

        // Estimates within 2 ms agree; a change smaller than that isn't applied.
        private const val AGREE_SAMPLES = 32

        // Mean power below about -60 dBFS (reference) and -75 dBFS (microphone) is too little to
        // go on.
        private const val MIN_REF_POWER = 1_000.0
        private const val MIN_MIC_POWER = 30.0
    }
}
