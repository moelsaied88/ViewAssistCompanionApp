package com.msp1974.vacompanion.broadcasts

import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WakeWordArbiterTest {

    private var now = 0L
    private val arbiter = WakeWordArbiter { now }

    private fun device(sender: String, level: Float?, score: Float = 0.9f, responding: Boolean = false, threshold: Float? = null) =
        Contender(id = "$sender-1", sender = sender, score = score, levelDb = level, responding = responding, threshold = threshold)

    private fun nearMiss(sender: String, level: Float?, score: Float = 0.6f) =
        Contender(id = "$sender-near", sender = sender, score = score, levelDb = level, near = true)

    private fun pick(vararg contenders: Contender, lastHandler: String? = null) =
        WakeWordArbiter.pick(contenders.toList(), lastHandler)?.sender

    private fun decide(vararg contenders: Contender, group: String = "hey_jarvis") =
        arbiter.decide(group, contenders.toList())

    // ---- level is the main rule

    @Test
    fun theLoudestDeviceWinsWhenClearlyLoudest() {
        assertEquals("a", pick(device("a", -30f), device("b", -36f)))
    }

    @Test
    fun levelBeatsAHigherScore() {
        assertEquals("a", pick(device("a", -30f, score = 0.60f), device("b", -40f, score = 0.99f)))
    }

    @Test
    fun levelBeatsBeingTheLastToAnswer() {
        assertEquals("a", pick(device("a", -30f), device("b", -40f), lastHandler = "b"))
    }

    @Test
    fun thePickedDeviceIsTheLoudestOfSeveral() {
        assertEquals("c", pick(device("a", -40f), device("b", -38f), device("c", -29f)))
    }

    // ---- the margin

    @Test
    fun aGapOfLessThanTheMarginIsTooCloseToCall() {
        // 2 dB apart: level can't decide, so the last to answer does.
        assertEquals("b", pick(device("a", -30f), device("b", -32f), lastHandler = "b"))
    }

    @Test
    fun aGapOfExactlyTheMarginIsStillTooCloseToCall() {
        assertEquals("b", pick(device("a", -30f), device("b", -33f), lastHandler = "b"))
    }

    @Test
    fun aGapJustOverTheMarginIsDecidedOnLevel() {
        assertEquals("a", pick(device("a", -30f), device("b", -33.1f), lastHandler = "b"))
    }

    // ---- the fallbacks, in order

    @Test
    fun whenTooCloseAClearlyHigherScoreBeatsTheLastDeviceToAnswer() {
        assertEquals("a", pick(device("a", -30f, score = 0.99f), device("b", -31f, score = 0.70f), lastHandler = "b"))
    }

    @Test
    fun whenTooCloseAScoreExactlyTheMarginAheadStillBeatsTheLastDeviceToAnswer() {
        assertEquals("a", pick(device("a", -30f, score = 0.95f), device("b", -31f, score = 0.90f), lastHandler = "b"))
    }

    @Test
    fun whenTooCloseAndScoresAreCloseTheLastDeviceToAnswerIsPreferredEvenWithALowerScore() {
        assertEquals("b", pick(device("a", -30f, score = 0.94f), device("b", -31f, score = 0.90f), lastHandler = "b"))
    }

    @Test
    fun theScoreMustBeClearlyAheadOfEveryOtherCloseDevice() {
        // a is well ahead of b but not of c, so the score doesn't settle it and c, who answered last, does.
        assertEquals(
            "c",
            pick(device("a", -30f, score = 0.95f), device("b", -31f, score = 0.80f), device("c", -32f, score = 0.93f), lastHandler = "c")
        )
    }

    @Test
    fun scoresAreComparedAboveEachDevicesOwnThreshold() {
        // b's raw score is lower, but it is further above its stricter threshold.
        assertEquals(
            "b",
            pick(device("a", -30f, score = 0.90f, threshold = 0.80f), device("b", -31f, score = 0.88f, threshold = 0.70f), lastHandler = "a")
        )
    }

    @Test
    fun rawScoresAreComparedIfAnyDeviceGaveNoThreshold() {
        // Raw: a is 0.02 ahead, inside the margin, so the last to answer (b) decides.
        assertEquals(
            "b",
            pick(device("a", -30f, score = 0.90f, threshold = 0.80f), device("b", -31f, score = 0.88f), lastHandler = "b")
        )
    }

    @Test
    fun aLastHandlerOutsideTheCloseGroupIsIgnored() {
        // c answered last but is far quieter than a and b, so it is not in the running.
        assertEquals("a", pick(device("a", -30f, score = 0.95f), device("b", -31f, score = 0.80f), device("c", -50f), lastHandler = "c"))
    }

    @Test
    fun withNoLastHandlerTheHighestScoreWins() {
        assertEquals("b", pick(device("a", -30f, score = 0.80f), device("b", -31f, score = 0.95f)))
    }

    @Test
    fun withEqualScoresTheLowestDeviceIdWins() {
        assertEquals("a", pick(device("b", -30f, score = 0.9f), device("a", -31f, score = 0.9f)))
    }

    @Test
    fun aSingleDeviceWinsWhateverItsLevel() {
        assertEquals("a", pick(device("a", -75f)))
    }

    // ---- a device that gave no level

    @Test
    fun ifAnyDeviceHasNoLevelLevelsAreNotUsedAtAll() {
        // a is far louder, but b can't be compared with it, so the score decides.
        assertEquals("b", pick(device("a", -20f, score = 0.7f), device("b", null, score = 0.9f)))
    }

    @Test
    fun withoutLevelsAClearlyHigherScoreComesBeforeTheLastHandler() {
        assertEquals("b", pick(device("a", null, score = 0.7f), device("b", null, score = 0.9f), lastHandler = "a"))
    }

    @Test
    fun withoutLevelsTheLastHandlerStillComesBeforeACloseScore() {
        assertEquals("a", pick(device("a", null, score = 0.88f), device("b", null, score = 0.9f), lastHandler = "a"))
    }

    // ---- a device that is responding wins unless another heard it much louder

    @Test
    fun aRespondingDeviceWinsWhenTheOthersAreLouderByLessThanTheMargin() {
        assertEquals("b", pick(device("a", -30f), device("b", -38f, responding = true)))
    }

    @Test
    fun aRespondingDeviceWinsAtExactlyTheMargin() {
        assertEquals("b", pick(device("a", -30f), device("b", -40f, responding = true)))
    }

    @Test
    fun aDeviceMuchLouderThanTheRespondingOneWins() {
        // The speaker is plainly at a, not at b, which is answering someone else.
        assertEquals("a", pick(device("a", -18f), device("b", -34f, responding = true)))
    }

    @Test
    fun aRespondingDeviceWinsOverAHigherScoreAndOverBeingTheLastToAnswer() {
        assertEquals(
            "b",
            pick(device("a", -30f, score = 0.99f), device("b", -35f, score = 0.60f, responding = true), lastHandler = "a")
        )
    }

    @Test
    fun aRespondingDeviceWinsWithoutALevelToo() {
        assertEquals("b", pick(device("a", -20f), device("b", null, responding = true)))
    }

    @Test
    fun aRespondingDeviceWinsAgainstSeveralOthersThatAreNotMuchLouder() {
        assertEquals("c", pick(device("a", -20f), device("b", -22f), device("c", -26f, responding = true)))
    }

    @Test
    fun aRespondingDeviceFarQuieterThanSeveralOthersLosesToTheUsualRules() {
        assertEquals("a", pick(device("a", -20f), device("b", -22f), device("c", -60f, responding = true)))
    }

    @Test
    fun whenSeveralAreRespondingTheUsualRulesChooseAmongThem() {
        // The one that is not responding is not much louder; of the two that are, the louder wins.
        assertEquals(
            "c",
            pick(device("a", -35f), device("b", -42f, responding = true), device("c", -30f, responding = true))
        )
    }

    @Test
    fun theRespondingRuleIsOnlyAboutResponding() {
        // Nobody is responding, so it is the usual rules.
        assertEquals("a", pick(device("a", -30f), device("b", -45f)))
    }

    // ---- remembering who answered last

    @Test
    fun theDeviceThatAnsweredIsPreferredNextTimeWithinFiveMinutes() {
        val first = decide(device("a", -30f), device("b", -45f))!!
        assertEquals("a", first.winner.sender)

        now = 4 * 60 * 1000L // four minutes on
        val second = decide(device("a", -40f, score = 0.90f), device("b", -41f, score = 0.93f))!!
        assertEquals("a", second.winner.sender)
    }

    @Test
    fun afterFiveMinutesThePreviousAnswererNoLongerCounts() {
        decide(device("a", -30f), device("b", -45f))
        now = WakeWordArbiter.LAST_HANDLER_MEMORY_MS + 1
        val second = decide(device("a", -40f, score = 0.90f), device("b", -41f, score = 0.93f))!!
        assertEquals("b", second.winner.sender)
    }

    @Test
    fun theMemoryIsKeptPerWakeWord() {
        decide(device("a", -30f), device("b", -45f), group = "hey_jarvis")
        val other = decide(device("a", -40f, score = 0.90f), device("b", -41f, score = 0.93f), group = "computer")!!
        assertEquals("b", other.winner.sender)
    }

    @Test
    fun aDeviceThatOnlyInterruptedItsResponseIsNotRememberedAsHavingAnswered() {
        decide(device("a", -30f, responding = true), device("b", -31f))
        now = 10_000L
        // a would be preferred if it counted as the last to answer; it doesn't, so the score decides.
        val next = decide(device("a", -40f, score = 0.90f), device("b", -41f, score = 0.93f))!!
        assertEquals("b", next.winner.sender)
    }

    // ---- near misses

    @Test
    fun aNearMissThatIsClearlyTheLoudestWins() {
        // Next to the bedroom Portal (a near miss), across the house from the living room one.
        assertEquals("bedroom", pick(device("living", -34f), nearMiss("bedroom", -18f)))
    }

    @Test
    fun aNearMissThatIsNotClearlyTheLoudestLoses() {
        assertEquals("living", pick(device("living", -30f), nearMiss("bedroom", -28f)))
    }

    @Test
    fun aQuieterNearMissLoses() {
        assertEquals("living", pick(device("living", -20f), nearMiss("bedroom", -35f)))
    }

    @Test
    fun nearMissesAloneMeanNobodyAnswers() {
        assertNull(pick(nearMiss("a", -20f), nearMiss("b", -30f)))
        assertNull(decide(nearMiss("a", -20f)))
    }

    @Test
    fun aNearMissIsIgnoredOnceTheSameDeviceReportsTheWakeWord() {
        // b's near miss was the rise of its own detection, which is what counts.
        assertEquals("a", pick(device("a", -20f), nearMiss("b", -10f), device("b", -24f)))
    }

    @Test
    fun withoutLevelsANearMissNeverWins() {
        assertEquals("a", pick(device("a", null, score = 0.8f), nearMiss("b", -10f)))
    }

    @Test
    fun aMuchLouderNearMissBeatsARespondingDevice() {
        assertEquals("b", pick(device("a", -40f, responding = true), nearMiss("b", -15f)))
    }

    @Test
    fun aDecisionWithNoWinnerIsNotALateVerdict() {
        decide(nearMiss("a", -20f))
        now = 100L
        assertNull(arbiter.lateVerdict("hey_jarvis"))
    }

    // ---- nothing to decide, late arrivals

    @Test
    fun noContendersMeansNoDecision() {
        assertNull(arbiter.decide("hey_jarvis", emptyList()))
    }

    @Test
    fun theDecisionNamesTheWinningReport() {
        val decision = decide(device("a", -30f), device("b", -45f))!!
        assertEquals("a-1", decision.winnerId)
    }

    @Test
    fun aLateReportIsToldWhoWonRatherThanLeftToGoAhead() {
        val decision = decide(device("a", -30f), device("b", -45f))!!
        now = 400L
        assertEquals(decision.winnerId, arbiter.lateVerdict("hey_jarvis"))
    }

    @Test
    fun aReportThatArrivesAfterAnInterruptionWasDecidedLosesToTheInterruptingDevice() {
        val decision = decide(device("a", -50f, responding = true))!!
        now = 300L
        assertEquals(decision.winnerId, arbiter.lateVerdict("hey_jarvis"))
    }

    @Test
    fun aReportLongAfterTheDecisionIsAFreshWakeWord() {
        decide(device("a", -30f), device("b", -45f))
        now = WakeWordArbiter.LATE_ARRIVAL_MS
        assertNull(arbiter.lateVerdict("hey_jarvis"))
    }

    @Test
    fun someoneElseSayingItASecondLaterGetsTheirOwnAnswer() {
        decide(device("a", -30f), device("b", -45f))
        now = 1_000L
        assertNull(arbiter.lateVerdict("hey_jarvis"))
    }

    @Test
    fun nothingIsLateBeforeTheFirstDecision() {
        assertNull(arbiter.lateVerdict("hey_jarvis"))
    }

    @Test
    fun lateVerdictsAreKeptPerWakeWord() {
        decide(device("a", -30f), device("b", -45f), group = "hey_jarvis")
        assertNull(arbiter.lateVerdict("computer"))
        assertTrue(arbiter.lateVerdict("hey_jarvis") != null)
    }

    // ---- which rule chose

    private fun rule(vararg contenders: Contender, lastHandler: String? = null) =
        WakeWordArbiter.pickWithRule(contenders.toList(), lastHandler)?.rule

    @Test
    fun theRuleSaysWhyTheWinnerWasPicked() {
        assertEquals(WakeWordArbiter.Rule.ONLY_ONE_HEARD, rule(device("a", -30f)))
        assertEquals(WakeWordArbiter.Rule.ONLY_ONE_HEARD, rule(device("a", -30f), nearMiss("b", -31f)))
        assertEquals(WakeWordArbiter.Rule.LOUDEST_BY_MARGIN, rule(device("a", -30f), device("b", -36f)))
        assertEquals(WakeWordArbiter.Rule.NEAR_MISS_LOUDEST, rule(device("a", -40f), nearMiss("b", -30f)))
        assertEquals(WakeWordArbiter.Rule.LAST_HANDLER, rule(device("a", -30f), device("b", -31f), lastHandler = "b"))
        assertEquals(WakeWordArbiter.Rule.SCORE_BY_MARGIN, rule(device("a", -30f, score = 0.7f), device("b", -31f, score = 0.9f)))
        assertEquals(WakeWordArbiter.Rule.SCORE, rule(device("a", -30f, score = 0.90f), device("b", -31f, score = 0.92f)))
        assertEquals(WakeWordArbiter.Rule.ID, rule(device("a", -30f), device("b", -31f)))
    }

    @Test
    fun aRespondingDeviceWinsByTheRespondingRuleUnlessAnotherIsMuchLouder() {
        assertEquals(
            WakeWordArbiter.Rule.RESPONDING_MARGIN,
            rule(device("a", -36f, responding = true), device("b", -30f)),
        )
        assertEquals(
            WakeWordArbiter.Rule.LOUDEST_BY_MARGIN,
            rule(device("a", -45f, responding = true), device("b", -30f)),
        )
        // Without levels the responding device always gets it.
        assertEquals(WakeWordArbiter.Rule.RESPONDING_MARGIN, rule(device("a", null, responding = true), device("b", null)))
        // Two responding: the usual rules choose between them.
        assertEquals(
            WakeWordArbiter.Rule.LOUDEST_BY_MARGIN,
            rule(device("a", -30f, responding = true), device("b", -40f, responding = true), device("c", -35f)),
        )
    }

    @Test
    fun theRuleAlwaysGoesWithTheSameWinnerAsPick() {
        val cases = listOf(
            listOf(device("a", -30f), device("b", -36f)),
            listOf(device("a", -30f), device("b", -31f)),
            listOf(device("a", -40f), nearMiss("b", -30f)),
            listOf(device("a", -36f, responding = true), device("b", -30f)),
        )
        for (c in cases) {
            assertEquals(WakeWordArbiter.pick(c, "b")?.id, WakeWordArbiter.pickWithRule(c, "b")?.contender?.id)
        }
        assertNull(WakeWordArbiter.pickWithRule(listOf(nearMiss("a", -30f)), null))
    }

    @Test
    fun theDecisionCarriesItsRule() {
        assertEquals(WakeWordArbiter.Rule.LOUDEST_BY_MARGIN, decide(device("a", -30f), device("b", -36f))?.rule)
    }
}
