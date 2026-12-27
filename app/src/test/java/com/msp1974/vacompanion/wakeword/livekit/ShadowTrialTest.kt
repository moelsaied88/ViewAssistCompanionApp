package com.msp1974.vacompanion.wakeword.livekit

import org.junit.Test

class ShadowTrialTest {
    @Test fun partialReadsAreIsolatedAndCallerKeepsItsBuffer() {
        val pipe = ShadowBuffer()
        val x = ShortArray(2560) { it.toShort() }
        val output = ShortArray(1280)
        pipe.offer(x.copyOfRange(0, 639), 0)
        check(!pipe.take(output) { 0L })
        pipe.offer(x.copyOfRange(639, 2560), 80)
        check(pipe.take(output) { 80L } && output.indices.all { output[it] == it.toShort() })
        check(pipe.take(output) { 80L } && output.indices.all { output[it] == (1280+it).toShort() })
        check(!pipe.take(output) { 80L } && x.indices.all { x[it] == it.toShort() })
        pipe.offer(x, 160)
        x.fill(0)
        check(pipe.take(output) { 160L } && output[1] == 1.toShort())
        pipe.destroy()
        pipe.offer(x, 161)
        check(!pipe.take(output) { 161L })
    }

    @Test fun overloadAndGapsStopWithoutWaitingOrMixing() {
        val audio = ShortArray(1280)
        val pipe = ShadowBuffer()
        repeat(4) { pipe.offer(audio, 0) }
        check(pipe.stopped == "full" && !pipe.take(audio) { 0L })
        for (delta in listOf(-1L, 201L)) {
            val gap = ShadowBuffer()
            gap.offer(ShortArray(100), 10)
            gap.offer(audio, 10+delta)
            check(gap.stopped == "gap" && !gap.take(audio) { 30L })
        }
        val mixed = ShadowBuffer()
        mixed.offer(ShortArray(640), 1, .8f)
        mixed.offer(ShortArray(640), 2, .7f)
        check(mixed.stopped == "mixed")
        val stale = ShadowBuffer()
        stale.offer(audio, 0)
        check(!stale.take(audio) { 121L } && stale.stopped == "stale")
        check(ShadowBuffer().also { it.offer(ShortArray(2561), 1) }.stopped == "input")
    }

    @Test fun reportUsesOnlyCompleteWindowsAndFixedFields() {
        val bins = ShadowBins()
        val all = floatArrayOf(.64f, .64f, .50f, .98f, .50f)
        val low = floatArrayOf(.63f, .63f, .49f, .97f, .49f)
        repeat(25) { check(bins.step(all, .64f, 1) == null) }
        repeat(62) { check(bins.step(low, .64f, 1) == null) }
        check(bins.step(low,.64f,2) == "v=2 steps=88 bits=0 gate=64 maxMs=2")
        repeat(62) { bins.step(low,.64f,1) }
        check(bins.step(all,.64f,2) == "v=2 steps=151 bits=127 gate=64 maxMs=2")
        repeat(62) { bins.step(low,.64f,1) }
        check(bins.step(all,.70f,1) == "v=2 steps=214 mixed maxMs=1")
        // Both phases flag at different times in one bin. No same-step consensus.
        bins.step(low.clone().apply { this[2] = .51f }, .64f, 1)
        repeat(61) { bins.step(low,.64f,1) }
        check(bins.step(low.clone().apply { this[4] = .51f },.64f,1)!!
            .contains("bits=84 gate=64"))
        for (i in 0..4) {
            val one = FloatArray(5)
            one[i] = 1f
            repeat(62) { bins.step(one,.8f,1) }
            val expected = if (i == 2) 68 else 1 shl i
            check(bins.step(one,.8f,1)!!.contains("bits=$expected gate=80"))
        }
    }

    @Test fun secondPassOnlyRescuesLocalPlayback() {
        val frame = ShortArray(1280)
        val pipe = ShadowBuffer()
        pipe.offer(frame, 0, .64f, true)
        pipe.offer(frame, 80, .64f, false)
        check(pipe.take(frame) { 80 } && pipe.playing)
        check(pipe.take(frame) { 80 } && !pipe.playing)
        pipe.offer(ShortArray(640), 160, .64f, true)
        pipe.offer(ShortArray(640), 200, .64f, false)
        check(pipe.stopped == "mixed")

        val bins = ShadowBins()
        val offsetOnly = floatArrayOf(0f,0f,0f,0f,.5f)
        repeat(25) { bins.step(offsetOnly,.64f,1) }
        repeat(62) { bins.step(offsetOnly,.64f,1) }
        check(bins.step(offsetOnly,.64f,1)!!.contains("bits=16 gate=64"))
        repeat(62) { bins.step(offsetOnly,.64f,1,true) }
        check(bins.step(offsetOnly,.64f,1,true)!!.contains("bits=80 gate=64"))
        repeat(62) { bins.step(offsetOnly,.64f,1,true) }
        check(bins.step(offsetOnly,.64f,1)!!.contains("mixed"))
    }

    @Test fun rejectSlowOrInvalidInference() {
        val ok = FloatArray(5)
        val bins = ShadowBins()
        check(bins.step(ok,.64f,36) == null)
        check(bins.step(ok,.64f,75) == null)
        check(bins.step(ok,.64f,36) == "overrun")
        check(ShadowBins().step(ok,.64f,76) == "overrun")
        check(runCatching { bins.step(floatArrayOf(Float.NaN,0f,0f,0f,0f),.64f,0) }.isFailure)
        check(runCatching { bins.step(ok,Float.NaN,0) }.isFailure)
        check(runCatching { bins.step(FloatArray(4),.64f,0) }.isFailure)
    }
}
