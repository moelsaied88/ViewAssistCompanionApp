package com.msp1974.vacompanion.wakeword.livekit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class JarvisSecondaryStatusTest {
    private val status = JarvisSecondaryStatus

    private fun publish(session: Long, at: Long, state: String, reason: String? = null) =
        status.publish(session, at, state, 32, 27, 2, 1, 0, reason, 3, 80, 500, 70, 122)

    @Test fun staleInputIsDistinctFromNoInputAndTerminal() {
        val session = status.begin(0)
        assertEquals("no_input", status.snapshot(40_000)?.freshness)
        publish(session, 100, "cooldown", "overload")
        assertEquals("fresh", status.snapshot(30_100)?.freshness)
        assertEquals("stale", status.snapshot(30_101)?.freshness)
        assertEquals(100L, status.snapshot(30_101)?.observedAt)
        publish(session, 30_102, "cancelled", "cancelled")
        publish(session, 30_103, "active")
        assertEquals("terminal", status.snapshot(99_999)?.freshness)
        assertEquals("cancelled", status.snapshot(99_999)?.state)
    }

    @Test fun subscriptionReplacementResetsCountersAndRejectsLateUpdates() {
        val first = status.begin(0)
        publish(first, 100, "active")
        val second = status.begin(110)
        publish(first, 120, "closed", "closed")
        assertEquals(JarvisSecondaryStatus.Snapshot(second, 110, "starting"), status.snapshot(120))
        publish(second, 150, "active", "arbitrary text")
        publish(second, 140, "cooldown")
        publish(second, 160, "arbitrary text")
        assertEquals("active", status.snapshot(160)?.state)
        assertNull(status.snapshot(160)?.reason)
    }

    @Test fun rateLimitAndDeduplicationArePerConnection() {
        val reporter = JarvisSecondaryStatus.Reporter()
        val session = status.begin(0)
        assertEquals("no_input", reporter.poll(0)?.freshness)
        assertNull(reporter.poll(30_000))
        publish(session, 31_000, "active")
        assertEquals("fresh", reporter.poll(33_000)?.freshness)
        publish(session, 45_000, "active")
        assertNull(reporter.poll(62_999))
        assertEquals(45_000L, reporter.poll(63_000)?.observedAt)
        assertEquals("stale", reporter.poll(93_000)?.freshness)
        assertNull(reporter.poll(123_000))
        assertEquals("stale", JarvisSecondaryStatus.Reporter().poll(123_000)?.freshness)
    }
}
