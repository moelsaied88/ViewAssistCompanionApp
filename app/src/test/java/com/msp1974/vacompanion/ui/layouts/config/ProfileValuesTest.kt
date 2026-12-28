package com.msp1974.vacompanion.ui.layouts.config

import org.junit.Assert.*
import org.junit.Test

class ProfileValuesTest {
    private val base = ProfileValues(56, 69, 81, 91, false, 240)
    private val room = RoomProfile(ProfileRoom.BEDROOM, "r1", base, base, false, 75, canEdit = true)

    private fun rejects(block: () -> Unit) {
        assertTrue(runCatching(block).isFailure)
    }

    @Test fun roundTripKeepsDisabledOccupancyAndInactiveValues() {
        val edited = base.copy(quiet = 70)
        assertEquals(edited, ProfileValues.parse(edited.fields()))
        assertFalse(edited.occupancy)
        assertEquals(base.vacant, edited.vacant)
        assertEquals(base.hold, edited.hold)
        assertEquals("0.70", profileScore(edited.quiet))
        assertEquals("1.00", profileScore(100))
    }

    @Test fun boundariesAndStep() {
        ProfileValues(50, 50, 70, 70, false, 30)
        ProfileValues(100, 100, 100, 100, true, 900)
        rejects { base.copy(quiet = 49) }
        rejects { base.copy(tv = 101) }
        rejects { base.copy(music = 69) }
        rejects { base.copy(vacant = 101) }
        for (bad in listOf(0, 31, 899, 930)) rejects { base.copy(hold = bad) }
    }

    @Test fun malformedFieldsCannotBecomeDefaults() {
        rejects { ProfileValues.parse(base.fields() - "occupancy") }
        rejects { ProfileValues.parse(base.fields() + ("occupancy" to "false")) }
        rejects { ProfileValues.parse(base.fields() + ("tv" to 60.5)) }
        rejects { ProfileValues.parse(base.fields() + ("extra" to 5)) }
        rejects { room.copy(revision = " ") }
        rejects { room.copy(active = 101) }
    }

    @Test fun readbackMustMatchRoomAndEditEvenWhenActiveLags() {
        val saved = base.copy(music = 87)
        val result = room.copy(revision = "r2", values = saved, custom = true)
        room.verifyWrite(result, saved)
        room.verifyWrite(result.copy(active = null), saved)
        rejects { room.verifyWrite(result.copy(room = ProfileRoom.KITCHEN), saved) }
        rejects { room.verifyWrite(result.copy(revision = room.revision), saved) }
        rejects { room.verifyWrite(result.copy(custom = false), saved) }
        rejects { room.verifyWrite(result.copy(defaults = saved), saved) }
        rejects { room.copy(active = null).verifyWrite(result, saved) }
        rejects { room.verifyWrite(room, saved) }
    }

    @Test fun viewOnlyCannotSaveOrResetEvenWithAReportedThreshold() {
        val kiosk = room.copy(canEdit = false)
        assertFalse(kiosk.editable)
        assertTrue(room.editable)
        assertFalse(room.copy(active = null).editable)
        rejects { kiosk.verifyWrite(room.copy(revision = "r2"), null) }
        rejects { kiosk.verifyWrite(room.copy(revision = "r3", custom = true), base) }
    }

    @Test fun warningsFollowRoomDefaultsAndEnabledOccupancy() {
        for (which in ProfileRoom.entries) {
            val d = ProfileValues(when (which) {
                ProfileRoom.LIVING -> 64
                ProfileRoom.KITCHEN -> 80
                ProfileRoom.BEDROOM -> 70
            }, if (which == ProfileRoom.BEDROOM) 75 else 85, 90, 95, which != ProfileRoom.BEDROOM, 180)
            val profile = room.copy(room = which, defaults = d, values = d)
            assertTrue(profile.lowerScores(d).isEmpty())
            assertTrue(profile.lowerScores(d.copy(tv = 100, music = 100)).isEmpty())
            assertEquals(listOf("TV"), profile.lowerScores(d.copy(tv = d.tv - 1)))
            assertEquals(listOf("Music"), profile.lowerScores(d.copy(music = 89)))
            val low = d.copy(quiet = 50, tv = 50, music = 70, vacant = 70)
            assertEquals(listOf("Quiet", "TV", "Music"), profile.lowerScores(low.copy(occupancy = false)))
            assertEquals(listOf("Quiet", "TV", "Music", "Vacant"), profile.lowerScores(low.copy(occupancy = true)))
        }
    }

    @Test fun resetMustReturnTheExpectedDefaultsAndClearOverride() {
        val changed = room.copy(revision = "r0", values = base.copy(occupancy = true), custom = true)
        changed.verifyWrite(room, null)
        rejects { changed.verifyWrite(room.copy(revision = changed.revision), null) }
        rejects { changed.verifyWrite(room.copy(custom = true), null) }
        rejects { changed.verifyWrite(room.copy(values = changed.values), null) }
        rejects { changed.verifyWrite(room.copy(defaults = changed.values), null) }
    }
}
