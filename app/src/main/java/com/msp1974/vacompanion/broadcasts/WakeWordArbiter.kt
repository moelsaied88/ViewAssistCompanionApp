package com.msp1974.vacompanion.broadcasts

import android.os.SystemClock

/**
 * Picks which device answers a wake word that several heard. The master runs this; it holds no
 * network code so the rules can be tested on their own.
 *
 * Decisions are kept per "group", which the master makes the wake word: devices compete for a wake
 * word wherever they are, and only those that reported hearing it are among the contenders.
 *
 * The rules, in order, among the devices that reported:
 *  0. A device that is responding to someone wins, as the wake word interrupts its response, unless
 *     another device heard it more than [RESPONDING_MARGIN_DB] louder: then the speaker is plainly
 *     at that other device (in another room, say) and the usual rules apply. (If several are
 *     responding, the rules below choose among them.) Without levels to compare, it always wins.
 *  1. The loudest, by calibrated mic level - the assumption being that the speaker is nearest to
 *     it - but only if it beats the next by [LEVEL_MARGIN_DB]. Devices within that margin of the
 *     loudest are too close to call and go on to the next rules.
 *     In a close group, prefer the only device reporting clear foreground speech.
 *  2. The clearly highest wake word score: ahead of every other by [SCORE_MARGIN]. The engine heard
 *     the wake word plainly there, which beats habit.
 *  3. The device that last handled this wake word, if that was within [LAST_HANDLER_MEMORY_MS].
 *  4. The highest wake word score, however slightly.
 *  5. The lowest device id, so every master reaches the same answer.
 *
 * Scores are compared as how far each is above its own device's threshold when every contender gave
 * its threshold, so a device with a stricter threshold isn't held back by it; otherwise (an older
 * version among them) the raw scores are compared.
 *
 * If any contender didn't report a level (an older version, say), levels are not used at all and
 * the decision starts at rule 2, since a level can't be compared with a missing one.
 *
 * A "near miss" is a device whose score came close to its wake word threshold without reaching it.
 * It reports so the loudest device can still answer when the nearest one barely missed: it takes
 * part in rule 1 only, wins only by being the loudest by [LEVEL_MARGIN_DB], and never wins alone.
 * When a device reports a near miss and then the wake word itself, only the wake word counts.
 */
class WakeWordArbiter(private val clock: () -> Long = SystemClock::elapsedRealtime) {

    /**
     * One device's report of hearing the wake word. [levelDb] is null if it didn't give one.
     * [responding] means it was in the middle of a response when it heard it.
     */
    class Contender(
        val id: String,
        val sender: String,
        val score: Float,
        val levelDb: Float?,
        /** The wake word it heard; null from a version that doesn't say. */
        val wakeWord: String? = null,
        val responding: Boolean = false,
        /** It came close to its threshold without reaching it (see the class notes). */
        val near: Boolean = false,
        /** The wake word threshold in force on that device (0..1); null from a version that doesn't say. */
        val threshold: Float? = null,
        val foreground: Boolean = false,
        val clarity: Int? = null,
        val overlap: Boolean = false,
    )

    /** Which of the rules in the class notes picked the winner. [key] is the name sent to Home Assistant. */
    enum class Rule(val key: String) {
        /** Only one device heard the wake word, so there was nothing to choose. */
        ONLY_ONE_HEARD("only_one_heard"),
        /** A near miss that was the loudest of everyone by [LEVEL_MARGIN_DB]. */
        NEAR_MISS_LOUDEST("near_miss_loudest"),
        /** Rule 0: it was responding, and nobody heard it [RESPONDING_MARGIN_DB] louder. */
        RESPONDING_MARGIN("responding_margin"),
        /** Rule 1: the loudest by [LEVEL_MARGIN_DB]. */
        LOUDEST_BY_MARGIN("loudest_by_margin"),
        /** Rule 2: the highest wake word score by [SCORE_MARGIN]. */
        SCORE_BY_MARGIN("score_by_margin"),
        FOREGROUND("foreground"),
        CLEAR_SPEECH("clear_speech"),
        BACKGROUND_REJECTED("background_rejected"),
        DIRECT_OVER_OVERLAP("direct_over_overlap"),
        CONTINUATION("continuation"),
        /** Rule 3: it last handled this wake word. */
        LAST_HANDLER("last_handler"),
        /** Rule 4: the highest wake word score. */
        SCORE("score"),
        /** Rule 5: the lowest device id. */
        ID("id"),
    }

    class Picked(val contender: Contender, val rule: Rule)

    class Decision(val winnerId: String, val winner: Contender, val rule: Rule = Rule.ID)

    private class Handled(val sender: String, val at: Long)
    private class Decided(val winnerId: String, val at: Long)

    private val lastHandler = HashMap<String, Handled>()
    private val lastDecision = HashMap<String, Decided>()

    /**
     * Decides for [group] (the wake word) among [contenders]. Null if there were none, or if nobody
     * should answer (only near misses, or a near miss that wasn't clearly the loudest).
     */
    @Synchronized
    fun decide(group: String, contenders: List<Contender>): Decision? {
        if (contenders.isEmpty()) return null
        val now = clock()
        val last = lastHandler[group]?.takeIf { now - it.at in 0L..LAST_HANDLER_MEMORY_MS }
        val picked = pickWithRule(contenders, last?.sender, last != null && now - last.at <= 15_000L) ?: return null
        val best = picked.contender
        // A device that interrupted its response didn't answer anything new.
        if (!best.responding) lastHandler[group] = Handled(best.sender, now)
        lastDecision[group] = Decided(best.id, now)
        return Decision(best.id, best, picked.rule)
    }

    /**
     * For a report that arrives after [group]'s window closed: the winner of the decision just made,
     * so the late device can be told it lost instead of waiting and then answering as well. Null if
     * no decision was made lately, meaning this is a fresh wake word.
     */
    @Synchronized
    fun lateVerdict(group: String): String? {
        val decided = lastDecision[group] ?: return null
        return if (clock() - decided.at < LATE_ARRIVAL_MS) decided.winnerId else null
    }

    companion object {
        /** How much louder a device must be than the next to win on level alone. */
        const val LEVEL_MARGIN_DB = 3f

        /**
         * How much louder another device must have heard the wake word for a responding device not to
         * get it. Well above [LEVEL_MARGIN_DB], as the responding device is the one being talked to
         * unless the speaker is clearly elsewhere.
         */
        const val RESPONDING_MARGIN_DB = 10f

        /**
         * How far one wake word score must be ahead of every other to win before the last device to
         * answer does. Scores run 0..1; a gap this size is a plainly clearer hearing, not noise.
         */
        const val SCORE_MARGIN = 0.05f

        /** How long the device that last answered is preferred when levels are too close to call. */
        const val LAST_HANDLER_MEMORY_MS = 5 * 60 * 1000L

        /**
         * After a decision, reports for the same wake word arriving within this are late copies of the
         * words just decided on, not new. Portals that hear the same words report well inside the
         * decision window, so anything later is someone else saying it (in another room, say) and
         * gets its own answer, the way Nest speakers behave.
         */
        const val LATE_ARRIVAL_MS = 600L

        /** Applies the rules above. Null if nobody should answer. */
        fun pick(contenders: List<Contender>, lastHandler: String?): Contender? =
            pickWithRule(contenders, lastHandler)?.contender

        /** Applies the rules above and says which one chose. Null if nobody should answer. */
        fun pickWithRule(contenders: List<Contender>, lastHandler: String?, recent: Boolean = false): Picked? {
            // A near miss doesn't count once the same device has reported the wake word itself.
            val full = contenders.filterNot { it.near }.distinctBy { it.id }
            if (full.isEmpty()) return null
            // The optional overlap path may fill a miss but never take a
            // request away from a regular detection on a different Portal.
            val heard = full.filterNot { it.overlap }.ifEmpty { full }
            val heardBy = full.map { it.sender }.toSet()
            // A loud TV or music bed is not a nearby speaker. Retain the old rule
            // for peers that did not include any contrast measurement.
            val nearMisses = contenders.filter {
                it.near && it.sender !in heardBy && (it.clarity == null || it.clarity >= 6)
            }
            val levels = (heard + nearMisses).all { it.levelDb != null }

            // A near miss wins only by being clearly the loudest of everyone.
            if (levels && nearMisses.isNotEmpty()) {
                val all = heard + nearMisses
                val loudest = all.maxBy { it.levelDb!! }
                if (loudest.near && all.none {
                        it !== loudest && it.levelDb!! >= loudest.levelDb!! -
                            (if (it.responding) RESPONDING_MARGIN_DB else LEVEL_MARGIN_DB)
                    }) {
                    return Picked(loudest, Rule.NEAR_MISS_LOUDEST)
                }
            }
            if (heard.size == 1) return Picked(heard.first(),
                if (heard.size < full.size) Rule.DIRECT_OVER_OVERLAP else Rule.ONLY_ONE_HEARD)

            // Rule 0: a device that is responding gets the wake word, unless another heard it much louder.
            val responding = heard.filter { it.responding }
            val candidates = when {
                responding.isEmpty() -> heard
                levels -> {
                    val loudest = (heard + nearMisses).maxOf { it.levelDb!! }
                    responding.filter { it.levelDb!! >= loudest - RESPONDING_MARGIN_DB }.ifEmpty { heard }
                }
                else -> responding
            }
            // In a two-way contest the room with sustained foreground speech
            // may beat a moderately louder, nearly steady source. Require
            // agreement on signal, score and a margin beyond normal noise.
            if (candidates.size == 2 && responding.isEmpty() && candidates.all {
                    it.levelDb?.isFinite() == true && it.clarity != null && it.score.isFinite()
                }) {
                val clear = candidates.maxBy { it.clarity!! }
                val noisy = candidates.first { it !== clear }
                val delta = noisy.levelDb!! - clear.levelDb!!
                val strength = scoreOf(candidates)
                if (clear.clarity!! >= 12 && noisy.clarity!! <= 3 && !noisy.foreground &&
                    clear.foreground && delta > LEVEL_MARGIN_DB && delta <= 6f &&
                    strength(noisy) - strength(clear) < SCORE_MARGIN - SCORE_EPSILON) {
                    return Picked(clear, Rule.BACKGROUND_REJECTED)
                }
            }
            val usable = if (candidates.all { it.levelDb != null }) {
                val loudest = candidates.maxOf { it.levelDb!! }
                candidates.filter { it.levelDb!! >= loudest - LEVEL_MARGIN_DB }
            } else {
                candidates
            }
            if (usable.size == 1) {
                // Several heard it, so one candidate means being the only one responding settled it.
                return Picked(usable.first(), if (candidates.size == 1) Rule.RESPONDING_MARGIN else Rule.LOUDEST_BY_MARGIN)
            }
            // Never override a clear level advantage, an interruption or a near-miss rule.
            if (usable.all { it.levelDb != null && !it.responding }) {
                usable.singleOrNull { it.foreground }?.let { return Picked(it, Rule.FOREGROUND) }
            }
            val score = scoreOf(usable)
            val best = usable.maxWith(compareBy<Contender> { score(it) }.thenByDescending { it.sender })
            // Only refine genuine ties among full detections. Keep the original
            // rules for older devices, interruptions and incomplete evidence.
            if (usable.all { it.levelDb?.isFinite() == true && it.clarity != null && !it.responding }) {
                val clear = usable.maxBy { it.clarity!! }
                if (clear.clarity!! >= 10 && usable.all { it === clear || clear.clarity!! - it.clarity!! >= 6 } &&
                    score(best) - score(clear) < SCORE_MARGIN - SCORE_EPSILON) {
                    return Picked(clear, Rule.CLEAR_SPEECH)
                }
                // In the first 15 s only, favour a continuing speaker over a
                // small model swing. A change of position or speech quality wins.
                if (recent) usable.firstOrNull { it.sender == lastHandler }?.let { old ->
                    if (old !== best && old.clarity!! >= 8 && clear.clarity!! - old.clarity!! <= 2 &&
                        usable.maxOf { it.levelDb!! } - old.levelDb!! <= 1.5f &&
                        score(best) - score(old) in SCORE_MARGIN..0.075f) {
                        return Picked(old, Rule.CONTINUATION)
                    }
                }
            }
            // Rule 2: the clearly highest score.
            if (usable.all { it === best || score(best) - score(it) >= SCORE_MARGIN - SCORE_EPSILON }) {
                return Picked(best, Rule.SCORE_BY_MARGIN)
            }
            usable.firstOrNull { it.sender == lastHandler }?.let { return Picked(it, Rule.LAST_HANDLER) }
            val scoreDecided = usable.none { it !== best && score(it) >= score(best) }
            return Picked(best, if (scoreDecided) Rule.SCORE else Rule.ID)
        }

        /** Float rounding slack, so a gap of exactly [SCORE_MARGIN] counts as reaching it. */
        private const val SCORE_EPSILON = 1e-4f

        /**
         * How [contenders]' scores are compared: above each one's own threshold if they all gave it,
         * else as they are.
         */
        private fun scoreOf(contenders: List<Contender>): (Contender) -> Float =
            if (contenders.all { it.threshold != null }) {
                { c: Contender -> c.score - c.threshold!! }
            } else {
                { c: Contender -> c.score }
            }
    }
}
