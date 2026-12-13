package com.msp1974.vacompanion.broadcasts

import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeVoteTest {

    private val kitchen = "11111111-aaaa-bbbb-cccc-000000000001"
    private val living = "11111111-aaaa-bbbb-cccc-000000000002"
    private val bedroom = "11111111-aaaa-bbbb-cccc-000000000003"

    private fun heard(device: String, level: Float?, score: Float = 0.9f, responding: Boolean = false, n: Int = 1) =
        Contender("$device-$n", device, score, level, "hey_jarvis", responding)

    private fun nearMiss(device: String, level: Float?, n: Int = 1) =
        Contender("$device-$n", device, 0.6f, level, "hey_jarvis", near = true)

    private fun decide(contenders: List<Contender>) = WakeWordArbiter { 0L }.decide("hey_jarvis", contenders)

    @Test
    fun aDetectionIdNamesItsDevice() {
        assertEquals(kitchen, WakeVote.deviceOf("$kitchen-12"))
        assertEquals("odd", WakeVote.deviceOf("odd"))
    }

    @Test
    fun theMasterSeesEverything() {
        val contenders = listOf(heard(living, -41.26f, 0.934f), heard(kitchen, -30.04f, 0.71f))
        val vote = WakeVote.ofDecision(living, contenders, decide(contenders))
        assertEquals(kitchen, vote.winner)
        assertEquals(WakeVote.Role.LOST, vote.role)
        assertEquals("loudest_by_margin", vote.rule)
        assertEquals("hey_jarvis", vote.wakeWord)
        assertTrue(vote.master)
        // Loudest first, rounded.
        assertEquals(listOf(kitchen, living), vote.contenders.map { it.device })
        assertEquals(-30.0f, vote.contenders[0].levelDb!!, 0.001f)
        assertEquals(0.71f, vote.contenders[0].score!!, 0.001f)
        assertTrue(vote.contenders[0].winner)
        assertFalse(vote.contenders[1].winner)
        assertEquals(-41.3f, vote.contenders[1].levelDb!!, 0.001f)
    }

    @Test
    fun theMasterWinningSaysWon() {
        val contenders = listOf(heard(living, -30f), heard(kitchen, -40f))
        assertEquals(WakeVote.Role.WON, WakeVote.ofDecision(living, contenders, decide(contenders)).role)
    }

    @Test
    fun onlyNearMissesMeansNoWinner() {
        val contenders = listOf(nearMiss(kitchen, -30f))
        val vote = WakeVote.ofDecision(kitchen, contenders, decide(contenders))
        assertEquals("", vote.winner)
        assertEquals(WakeVote.Role.NEAR_MISS, vote.role)
        assertEquals(WakeVote.RULE_NO_WINNER, vote.rule)
    }

    @Test
    fun aNearMissThatWinsSaysWon() {
        val contenders = listOf(heard(living, -45f), nearMiss(kitchen, -30f))
        val vote = WakeVote.ofDecision(kitchen, contenders, decide(contenders))
        assertEquals(WakeVote.Role.WON, vote.role)
        assertEquals("near_miss_loudest", vote.rule)
        assertTrue(vote.contenders.first { it.device == kitchen }.near)
    }

    @Test
    fun aNearMissFollowedByTheWakeWordIsNotANearMiss() {
        val contenders = listOf(nearMiss(kitchen, -36f, n = 1), heard(kitchen, -36f, n = 2), heard(living, -30f))
        assertEquals(WakeVote.Role.LOST, WakeVote.ofDecision(kitchen, contenders, decide(contenders)).role)
    }

    @Test
    fun anotherDeviceSeesWhatTheMessageCarries() {
        val contenders = listOf(
            heard(living, -41.26f, 0.93f),
            heard(kitchen, -30.04f, 0.71f, responding = true),
            nearMiss(bedroom, null),
        )
        val decision = decide(contenders)!!
        val ids = contenders.map { it.id }
        val detail = WakeVote.wireDetail(contenders)

        val vote = WakeVote.ofMessage(kitchen, decision.winnerId, ids, decision.rule.key, "hey_jarvis", detail) { false }
        assertEquals(kitchen, vote.winner)
        assertEquals(WakeVote.Role.WON, vote.role)
        assertEquals("responding_margin", vote.rule)
        assertFalse(vote.master)
        assertEquals(listOf(kitchen, living, bedroom), vote.contenders.map { it.device })
        assertTrue(vote.contenders[0].responding)
        assertTrue(vote.contenders[0].winner)
        assertEquals(-41.3f, vote.contenders[1].levelDb!!, 0.001f)
        assertNull(vote.contenders[2].levelDb)
        assertTrue(vote.contenders[2].near)

        assertEquals(
            WakeVote.Role.NEAR_MISS,
            WakeVote.ofMessage(bedroom, decision.winnerId, ids, decision.rule.key, null, detail) { false }.role,
        )
        assertEquals(
            WakeVote.Role.DID_NOT_HEAR,
            WakeVote.ofMessage("other", decision.winnerId, ids, decision.rule.key, null, detail) { false }.role,
        )
    }

    @Test
    fun anOlderMastersDecisionStillGivesWinnerAndRole() {
        val ids = listOf("$kitchen-4", "$living-9")
        val lost = WakeVote.ofMessage(living, "$kitchen-4", ids, null, "hey_jarvis", null) { false }
        assertEquals(kitchen, lost.winner)
        assertEquals(WakeVote.Role.LOST, lost.role)
        assertEquals(WakeVote.RULE_UNKNOWN, lost.rule)
        assertTrue(lost.contenders.isEmpty())
        // Its own near miss is known from what it sent.
        val near = WakeVote.ofMessage(living, "$kitchen-4", ids, null, null, null) { it == "$living-9" }
        assertEquals(WakeVote.Role.NEAR_MISS, near.role)
        // Nobody answers.
        assertEquals(WakeVote.RULE_NO_WINNER, WakeVote.ofMessage(living, "", ids, null, null, null) { true }.rule)
    }

    @Test
    fun detailThatDoesNotMatchTheIdsIsIgnored() {
        val ids = listOf("$kitchen-4", "$living-9")
        val short = WakeVote.ofMessage(living, "$kitchen-4", ids, "score", null, listOf(listOf(-30f, 0.9f, 0f))) { false }
        assertTrue(short.contenders.isEmpty())
        assertEquals(WakeVote.Role.LOST, short.role)
        val thin = WakeVote.ofMessage(living, "$kitchen-4", ids, "score", null, listOf(listOf(-30f), listOf(-31f))) { false }
        assertTrue(thin.contenders.isEmpty())
    }

    @Test
    fun aDeviceAnsweringAloneIsTheOnlyContender() {
        val vote = WakeVote.solo(kitchen, WakeVote.RULE_UNCONTESTED, "hey_jarvis", 0.876f, -28.44f, false)
        assertEquals(kitchen, vote.winner)
        assertEquals(WakeVote.Role.WON, vote.role)
        assertEquals("uncontested", vote.rule)
        assertEquals(1, vote.contenders.size)
        assertEquals(0.88f, vote.contenders[0].score!!, 0.001f)
        assertEquals(-28.4f, vote.contenders[0].levelDb!!, 0.001f)
    }

    @Test
    fun theWireDetailIsShortAndInIdOrder() {
        val contenders = listOf(
            heard(living, -41.26f, 0.934f),
            nearMiss(kitchen, null),
            heard(bedroom, -30f, responding = true),
        )
        val detail = WakeVote.wireDetail(contenders)
        assertEquals(listOf(-41.3f, 0.93f, 0f), detail[0])
        assertEquals(listOf(null, 0.6f, 2f), detail[1])
        assertEquals(listOf(-30f, 0.9f, 1f), detail[2])
    }
}
