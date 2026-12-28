package com.msp1974.vacompanion.satellite

import com.msp1974.vacompanion.broadcasts.WakeWordArbiter
import org.junit.Test
import org.junit.Assert.*
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

class CueWindowTest {
    private val first = CueWindow.FIRST
    private fun showing(paint: Boolean = true) = CueWindow(0).apply {
        for (at in 0L..first step 250L) display(at)
        if (paint) painted(1, first)
    }

    @Test fun exactTenAndNoExtension() {
        val w = CueWindow(0)
        val claimed = mutableListOf<Int>()
        for (at in 0L..CueWindow.LIMIT step 100L) {
            val cue = w.display(at)
            if (cue > 0) w.painted(cue, at)
            if (w.claim(CueMark(at, .50f), at)) claimed += cue
        }
        assertEquals((1..10).toList(), claimed)
        assertEquals(182_000L, CueWindow.LIMIT)
        assertEquals(0, w.display(CueWindow.LIMIT))
        assertFalse(w.claim(CueMark(first, .80f), first))
    }

    @Test fun requiresFirstPaintAndNoPreCueBacklog() {
        val w = showing(false)
        assertFalse(w.claim(CueMark(first, .51f), first))
        w.painted(2, first)
        assertFalse(w.claim(CueMark(first, .51f), first))
        w.painted(1, first + 40)
        assertFalse(w.claim(CueMark(first, .51f), first + 40))
        assertTrue(w.claim(CueMark(first + 40, .51f), first + 41))
    }

    @Test fun rejectInvalidRoundedOrStaleScores() {
        val w = showing()
        for (s in listOf(.49999f, Float.NaN, Float.POSITIVE_INFINITY, 1.01f, -1f)) {
            assertFalse(w.claim(CueMark(first, s), first))
        }
        assertFalse(w.claim(CueMark(first, .60f), first + 241))
        assertFalse(w.claim(CueMark(first + 1, .60f), first))
        assertTrue(w.claim(CueMark(first, .50f), first + 240))
    }

    @Test fun identityAndDeadlineSurviveAsyncVote() {
        val w = showing()
        val m = CueMark(first, .52f)
        assertTrue(w.claim(m, first))
        assertFalse(w.current(CueMark(first, .52f), first))
        w.display(first + 600)
        assertTrue(w.current(m, first + 1000))
        assertFalse(w.current(m, first + 1001))
        w.stop()
        assertFalse(w.current(m, first + 700))
        assertEquals(0, w.display(first + 700))
    }

    @Test fun staleSheetAndSleep() {
        val w = showing()
        assertFalse(w.claim(CueMark(first + 751, .6f), first + 751))
        assertEquals(0, w.display(first + 751))
        assertEquals(0, w.display(first + 18_000))
        assertEquals(0, CueWindow(0).display(first))
        assertEquals(0, showing().display(first - 1))
    }

    @Test fun voteAcrossCueEndRejected() {
        val w = showing()
        for (delta in 500L..4500L step 500L) w.display(first + delta)
        val m = CueMark(first + 4999, .6f)
        assertTrue(w.claim(m, m.at))
        assertFalse(w.current(m, m.at + 1))
    }

    @Test fun onlyOneConcurrentClaim() {
        val w = showing()
        val go = CountDownLatch(1)
        val count = AtomicInteger()
        val jobs = List(16) { thread {
            go.await()
            if (w.claim(CueMark(first, .7f), first)) count.incrementAndGet()
        } }
        go.countDown()
        jobs.forEach { it.join() }
        assertEquals(1, count.get())
    }

    @Test fun captureIdentityIsExactAndBounded() {
        val stamps = CueClock()
        val frame = shortArrayOf(7)
        stamps.offer(frame, first - 1)
        assertNull(stamps.readAt(frame.copyOf()))
        assertEquals(first - 1, stamps.readAt(frame))
        assertFalse(showing().claim(CueMark(stamps.readAt(frame)!!, .6f), first))
        stamps.offer(frame, first)
        assertNull(stamps.readAt(frame))
        repeat(16) { stamps.offer(shortArrayOf(7), first + it) }
        assertNull(stamps.readAt(frame))
    }

    @Test fun ordinaryWakeKeepsPriorityOverLouderTrial() {
        val lower = WakeWordArbiter.Contender("trial", "a", .55f, -20f, overlap = true)
        val other = WakeWordArbiter.Contender("ordinary", "b", .81f, -45f)
        assertSame(other, WakeWordArbiter.pick(listOf(lower, other), "a"))
        assertSame(other, WakeWordArbiter.pick(listOf(other, lower), "a"))
        assertSame(lower, WakeWordArbiter.pick(listOf(lower), null))
    }
}
