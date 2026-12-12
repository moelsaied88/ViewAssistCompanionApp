package com.msp1974.vacompanion.device

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PresenceTrackerTest {

    @Test
    fun aFaceMakesSomeonePresentUntilNobodyIsSeenForFiveSeconds() {
        val presence = PresenceTracker()
        assertTrue(presence.onFace(0))
        assertFalse(presence.onFace(1000))
        assertEquals(PresenceTracker.Cause.FACE, presence.cause)
        assertFalse(presence.update(6000))
        assertTrue(presence.present)
        assertTrue(presence.update(6001))
        assertFalse(presence.present)
        assertFalse(presence.update(7000))
    }

    @Test
    fun largeMotionTwiceInARowCountsAsAnApproach() {
        val presence = PresenceTracker()
        assertFalse(presence.onMotion(0, 0.3f))
        assertTrue(presence.onMotion(250, 0.35f))
        assertEquals(PresenceTracker.Cause.MOTION, presence.cause)
    }

    @Test
    fun smallOrWholePictureMotionDoesNot() {
        val presence = PresenceTracker()
        for (t in 0L..2000L step 250) {
            assertFalse(presence.onMotion(t, 0.05f))
            assertFalse(presence.onMotion(t + 1, 0.95f))
        }
        // A large area that doesn't last isn't an approach either.
        assertFalse(presence.onMotion(3000, 0.3f))
        assertFalse(presence.onMotion(3250, 0.01f))
        assertFalse(presence.onMotion(3500, 0.3f))
        assertFalse(presence.present)
    }

    @Test
    fun resetSaysWhetherSomeoneWasPresent() {
        val presence = PresenceTracker()
        assertFalse(presence.reset())
        presence.onFace(0)
        assertTrue(presence.reset())
        assertFalse(presence.present)
    }
}
