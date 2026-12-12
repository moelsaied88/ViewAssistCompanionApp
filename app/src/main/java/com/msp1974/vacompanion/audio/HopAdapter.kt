package com.msp1974.vacompanion.audio

/**
 * Feeds the microphone's 10 ms frames ([frame] samples) to a model that works on hops of [hop]
 * samples and whose output trails its input by one hop, such as LocalVQE (256 samples, 16 ms).
 *
 * Every frame in gives a frame out, a fixed [LATENCY] later (30 ms for 160 into 256): the samples
 * a frame can be short of a whole hop, plus the model's own hop. While the model is not in use
 * (nothing playing), hops pass through unprocessed with the same delay, so the signal never jumps
 * when it is switched in or out. On the way back in, the model is first given the hop before, so
 * that the output it trails by belongs to the stream it is now continuing.
 *
 * Alongside each output frame comes the unprocessed microphone frame it was made from, for
 * comparing the two.
 */
class HopAdapter(private val frame: Int = 160, private val hop: Int = 256) {

    /** One hop through the model: fills [out] and returns 0, or returns an error code. */
    fun interface Model {
        fun process(mic: ShortArray, ref: ShortArray, out: ShortArray): Int
    }

    /** The prefill that keeps a whole frame ready to go out: [hop] less their common divisor. */
    val prefill = hop - gcd(frame, hop)

    /** Samples from a microphone sample going in to its processed sample coming out. */
    val latency = prefill + hop

    private val inMic = ShortArray(hop)
    private val inRef = ShortArray(hop)
    private var inFill = 0
    private val prevMic = ShortArray(hop)
    private val prevRef = ShortArray(hop)
    private val hopOut = ShortArray(hop)
    private val scratch = ShortArray(hop)

    // Output waiting to go out, processed and raw, as rings.
    private val ringSize = Integer.highestOneBit(prefill + hop + frame) * 2
    private val outRing = ShortArray(ringSize)
    private val rawRing = ShortArray(ringSize)
    private var readAt = 0L
    private var writeAt = prefill.toLong()

    // Whether the model holds the hop before the one it is given next.
    private var primed = false

    /** Hops the model processed. */
    var modelHops = 0L
        private set

    /**
     * Takes one frame of microphone ([mic] from [micOff]) and aligned reference ([ref] from
     * [refOff]) and writes the frame due out: processed to [out] from [outOff], unprocessed to
     * [raw] from [rawOff]. Hops completed by this frame go through [model] if it is not null,
     * else pass through. Returns 0, or the model's error code if it failed on a hop (that hop
     * passes through, and the model is given the hop before again next time).
     */
    fun process(
        mic: ShortArray, micOff: Int,
        ref: ShortArray, refOff: Int,
        model: Model?,
        out: ShortArray, outOff: Int,
        raw: ShortArray, rawOff: Int,
    ): Int {
        var status = 0
        var i = 0
        while (i < frame) {
            val take = minOf(frame - i, hop - inFill)
            System.arraycopy(mic, micOff + i, inMic, inFill, take)
            System.arraycopy(ref, refOff + i, inRef, inFill, take)
            inFill += take
            i += take
            if (inFill == hop) {
                val rc = runHop(model)
                if (rc != 0) status = rc
                inFill = 0
            }
        }
        for (k in 0 until frame) {
            val at = ((readAt + k) and (ringSize - 1L)).toInt()
            out[outOff + k] = outRing[at]
            raw[rawOff + k] = rawRing[at]
        }
        readAt += frame
        return status
    }

    /** Forgets the model's place, so it is given the hop before again when next used. */
    fun unprime() {
        primed = false
    }

    private fun runHop(model: Model?): Int {
        var rc = 0
        var processed = false
        if (model != null) {
            if (!primed) rc = model.process(prevMic, prevRef, scratch)
            if (rc == 0) rc = model.process(inMic, inRef, hopOut)
            processed = rc == 0
            primed = processed
            if (processed) modelHops++
        } else {
            primed = false
        }
        val source = if (processed) hopOut else prevMic
        for (k in 0 until hop) {
            val at = ((writeAt + k) and (ringSize - 1L)).toInt()
            outRing[at] = source[k]
            rawRing[at] = prevMic[k]
        }
        writeAt += hop
        // The hop just taken becomes the one before.
        System.arraycopy(inMic, 0, prevMic, 0, hop)
        System.arraycopy(inRef, 0, prevRef, 0, hop)
        return rc
    }

    companion object {
        /** For 10 ms frames into LocalVQE's 16 ms hops: 480 samples, 30 ms. */
        const val LATENCY = 480

        private tailrec fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)
    }
}
