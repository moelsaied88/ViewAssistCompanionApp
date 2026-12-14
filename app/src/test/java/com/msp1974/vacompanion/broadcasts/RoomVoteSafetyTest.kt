package com.msp1974.vacompanion.broadcasts

import com.msp1974.vacompanion.audio.MicLevelMonitor.WakeLevels
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender
import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Rule
import com.msp1974.vacompanion.satellite.PlaybackWake
import com.msp1974.vacompanion.wakeword.WakeWordEngineProvider.WakeWordDetection
import com.msp1974.vacompanion.wakeword.livekit.JarvisAgreement
import org.junit.Assert.*
import org.junit.Test

class RoomVoteSafetyTest {
    private fun vote(room: String, level: Float, lift: Int? = null, score: Float = 0.87f,
                     near: Boolean = false, foreground: Boolean = false,
                     responding: Boolean = false, overlap: Boolean = false) =
        Contender(room + if (near) "-1" else "-2", room, score, level, "hey_jarvis",
            responding, near, 0.80f, foreground, lift, overlap)

    private val clean = vote("north", -29f, 16, foreground = true)
    private val weak = vote("south", -24f, 2)
    private fun choose(vararg v: Contender) = WakeWordArbiter.pickWithRule(v.toList(), null)!!

    @Test fun lowContrastNearMissCannotStealDirectWake() {
        assertSame(clean, choose(clean, vote("south", -15f, 3, near = true)).contender)
        assertEquals(Rule.NEAR_MISS_LOUDEST, choose(clean, vote("south", -15f, 10, near = true)).rule)
        assertEquals(Rule.NEAR_MISS_LOUDEST, choose(clean, vote("south", -15f, near = true)).rule)
        assertNull(WakeWordArbiter.pick(listOf(vote("north",-24f,9,near = true)), null))
    }

    @Test fun protectInterruptionAgainstMarginalNearMiss() {
        val replying = vote("north", -30f, 9, responding = true)
        assertSame(replying, choose(replying, vote("east",-24f,12,near = true)).contender)
        assertEquals("east", choose(replying, vote("east",-18f,12,near = true)).contender.sender)
    }

    @Test fun steadyLoudRoomYieldsOnlyUnderStrongEvidence() {
        assertEquals(Rule.BACKGROUND_REJECTED, choose(clean, weak).rule)
        assertSame(clean, choose(weak, clean).contender)
        assertSame(weak, choose(weak, vote("north",-29f,14)).contender)
        assertEquals("south", choose(clean, vote("south",-20f,1)).contender.sender)
        assertEquals("south", choose(clean, vote("south",-24f,null)).contender.sender)
        assertEquals("south", choose(clean, vote("south",-24f,2,0.95f)).contender.sender)
        assertEquals("south", choose(clean, vote("south",-24f,2,responding = true)).contender.sender)
    }

    @Test fun overlapCanFillAMissButNeverSupplantDirect() {
        val extra = vote("other", -12f, 5, 0.75f, overlap = true)
        assertSame(extra, choose(extra).contender)
        assertEquals(Rule.DIRECT_OVER_OVERLAP, choose(clean,extra).rule)
        assertSame(clean, choose(extra, clean).contender)
        assertSame(clean, choose(vote("other",-11f,8,near=true),extra,clean).contender)
    }

    @Test fun lateReportCannotStartASecondDecision() {
        var time = 100L
        val rounds = WakeRounds(WakeWordArbiter { time })
        val a = rounds.collect("j", clean) { false }
        assertTrue(a.open)
        val b = rounds.collect("j",weak) { it.size == 2 }
        assertTrue(b.full)
        val verdict = rounds.finish(b.round!!)!!
        assertEquals(clean.id, verdict.decision!!.winnerId)
        assertNull(rounds.finish(a.round!!))
        assertEquals(clean.id, rounds.collect("j",weak) { false }.late)
        time += 601L
        val next = rounds.collect("j",weak) { false }
        assertTrue(next.open)
        assertNull(rounds.finish(a.round!!))
        assertEquals(weak.id, rounds.finish(next.round!!)!!.decision!!.winnerId)
    }

    @Test fun duplicateReportAndStaleTimerNeverAffectNextPhrase() {
        val rounds = WakeRounds(WakeWordArbiter { 200L })
        val near = vote("north",-23f,4,near = true)
        val first = rounds.collect("j",near) { false }.round!!
        assertFalse(rounds.collect("j",near) { it.size > 1 }.full)
        val result = rounds.finish(first)!!
        assertEquals(1,result.reports.size)
        assertNull(result.decision)
        val next = rounds.collect("j",clean) { true }
        assertNull(rounds.finish(first))
        assertEquals(clean.id, rounds.finish(next.round!!)!!.decision!!.winnerId)
    }

    @Test fun racingFinishersCanPublishOnlyOneWinner() {
        val rounds = WakeRounds(WakeWordArbiter { 200L })
        val round = rounds.collect("j",clean) { true }.round!!
        val gate = java.util.concurrent.CountDownLatch(1)
        val n = java.util.concurrent.atomic.AtomicInteger()
        val tasks = List(8) { Thread {
            gate.await()
            if (rounds.finish(round) != null) n.incrementAndGet()
        } }
        tasks.forEach { it.start() }
        gate.countDown()
        tasks.forEach { it.join(2000) }
        assertEquals(1,n.get())
        assertEquals(clean.id, rounds.collect("j",weak) { false }.late)
    }

    @Test fun roomCountsOnceWhenFullWakeFollowsNearMiss() {
        val all = listOf(vote("north",-15f,10,near=true),clean,weak)
        val d = WakeWordArbiter { 0L }.decide("hey_jarvis",all)!!
        val local = WakeVote.ofDecision("north",all,d)
        val remote = WakeVote.ofMessage("north",d.winnerId,all.map { it.id },d.rule.key,
            "hey_jarvis",WakeVote.wireDetail(all)) { false }
        for (v in listOf(local,remote)) {
            assertEquals(2,v.contenders.size)
            assertEquals(WakeVote.Role.WON,v.role)
            assertTrue(v.contenders.single { it.device=="north" }.winner)
            assertFalse(v.contenders.single { it.device=="north" }.near)
        }
    }

    @Test fun consensusRequiresHistoryAndThreeFramesAndResets() {
        val gate = JarvisAgreement()
        repeat(24) { gate.observe(0.67f,0.92f,false); assertNull(gate.overlapScore) }
        assertNull(gate.observe(0.67f,0.92f,false))
        assertEquals(0.67f,gate.overlapScore!!,0.001f)
        gate.reset()
        assertNull(gate.overlapScore)
        repeat(25) { gate.observe(0f,0.01f,false) }
        repeat(2) { gate.observe(0.69f,0.93f,false); assertNull(gate.overlapScore) }
        gate.observe(0.69f,0.93f,false)
        assertNotNull(gate.overlapScore)
        gate.observe(0.90f,0.95f,true)
        repeat(23) { gate.observe(0.7f,0.93f,false); assertNull(gate.overlapScore) }
        gate.observe(Float.NaN,1f,false)
        assertNull(gate.overlapScore)
    }

    @Test fun strictOverlapRequiresCurrentAndSustainedAgreementAndClearsOnGaps() {
        val gate = JarvisAgreement()
        repeat(24) { gate.observe(0.82f, 0.94f, false) }
        gate.observe(0.82f, 1f, false)
        assertFalse(gate.strongOverlap)
        repeat(2) { gate.observe(0.82f, 0.99f, false) }
        assertTrue(gate.strongOverlap)
        gate.observe(0.82f, 0.979f, false)
        assertFalse(gate.strongOverlap)
        gate.observe(0.82f, 1f, false)
        assertTrue(gate.strongOverlap)
        gate.reset()
        assertFalse(gate.strongOverlap)
        assertNull(gate.overlapScore)
    }

    @Test fun strictSettingsRequireStrongerIndependentSupportAndServerVerification() {
        val event = WakeWordDetection("hey_jarvis", "Hey Jarvis", false, 0.40f, overlapScore = 0.75f)
        val room = WakeLevels(-26f, -31f)
        fun qualify(e: WakeWordDetection, t: Float = 0.95f) =
            PlaybackWake.recoverOverlap(e, t, room, room)
        val strong = event.copy(strongOverlap = true)
        assertNull(qualify(event))
        assertNull(qualify(strong.copy(overlapScore = 0.749f)))
        assertNull(qualify(strong, 0.96f))
        assertNull(qualify(strong.copy(overlapScore = 0.95f)))
        assertNull(qualify(strong.copy(overlapScore = Float.NaN)))
        assertNull(PlaybackWake.recoverOverlap(strong, 0.95f, room, WakeLevels(-30f, -32f)))
        val candidate = qualify(strong)!!
        assertTrue(candidate.verifyPair && candidate.verifyOverlap)
        assertFalse(candidate.detected)
        assertEquals(0.75f, candidate.score, 0.001f)
    }

    @Test fun candidateNeedsBothLiftsAndAnOrdinaryThreshold() {
        val event=WakeWordDetection("hey_jarvis","Hey Jarvis",false,0.37f,overlapScore=0.66f)
        val room=WakeLevels(-26f,-31f)
        val voice=PlaybackWake.recoverOverlap(event,0.8f,room,room)!!
        assertTrue(voice.verifyPair && voice.verifyOverlap)
        assertFalse(voice.detected)
        assertNull(PlaybackWake.recoverOverlap(event,0.95f,room,room))
        assertNull(PlaybackWake.recoverOverlap(event,0.8f,WakeLevels(-24f,-25f),room))
        assertNull(PlaybackWake.recoverOverlap(event,0.8f,room,WakeLevels(-30f,-80f)))
        assertNull(PlaybackWake.recoverOverlap(event,0.8f,room,WakeLevels(null,null)))
        assertNull(PlaybackWake.recoverOverlap(event.copy(overlapScore=0.57f),0.8f,room,room))
        assertNull(PlaybackWake.recoverOverlap(event.copy(overlapScore=null),0.8f,room,room))
        assertNull(PlaybackWake.recoverOverlap(event.copy(detected=true),0.8f,room,room))
        assertNull(PlaybackWake.recoverOverlap(event.copy(wakeWordId="pause"),0.8f,room,room))
    }
}
