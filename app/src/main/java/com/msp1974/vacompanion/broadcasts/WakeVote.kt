package com.msp1974.vacompanion.broadcasts

import kotlin.math.roundToInt

/**
 * One device's view of a wake word vote, for Home Assistant's "Last wake vote" sensor: who answered,
 * what this device's part was, who else heard it and which rule chose. The master knows all of it;
 * the others know what the decision message carried (see [wireDetail]), which from an older master
 * is only the winner.
 *
 * Pure data and rules, no network or Android code, so it can be tested on its own.
 */
class WakeVote(
    /** The device (uuid) that answers; blank if nobody does (only near misses). */
    val winner: String,
    val role: Role,
    /** [WakeWordArbiter.Rule.key], or one of the RULE_ names below. */
    val rule: String,
    val wakeWord: String?,
    /** Everyone that reported, loudest first; empty if the decision didn't say. */
    val contenders: List<Entry>,
    /** This device made the decision. */
    val master: Boolean,
) {
    /** This device's part in the vote. [key] is the name sent to Home Assistant. */
    enum class Role(val key: String) {
        WON("won"),
        LOST("lost"),
        /** It only came close to its threshold, and wasn't given the wake word. */
        NEAR_MISS("near_miss"),
        /** Another device's vote: this one reported nothing. */
        DID_NOT_HEAR("did_not_hear"),
    }

    class Entry(
        val device: String,
        val levelDb: Float?,
        val score: Float?,
        val responding: Boolean,
        val near: Boolean,
        val winner: Boolean,
    )

    companion object {
        /** Nobody else listens for the wake word, so there was no vote. */
        const val RULE_UNCONTESTED = "uncontested"
        /** No master was known, so the device answered by itself. */
        const val RULE_NO_MASTER = "no_master"
        /** The master didn't answer in time, so the device answered by itself. */
        const val RULE_NO_DECISION = "no_decision"
        /** The report arrived after the vote was decided, so it lost to that vote's winner. */
        const val RULE_LATE = "late"
        /** Only near misses that weren't clearly the loudest: nobody answers. */
        const val RULE_NO_WINNER = "no_winner"
        /** The decision came from a version that doesn't say. */
        const val RULE_UNKNOWN = "unknown"

        const val FLAG_RESPONDING = 1
        const val FLAG_NEAR = 2

        /**
         * The most characters the decision's data may take with the detail in it. A datagram over
         * 1024 bytes is cut short by every receiver and then dropped, which would lose the decision
         * itself, so the detail is left out when it doesn't fit (the envelope and duck group need
         * the rest).
         */
        const val MAX_DATA_CHARS = 780

        /** The device of a detection id, which is "<device uuid>-<counter>". */
        fun deviceOf(detectionId: String): String = detectionId.substringBeforeLast('-', detectionId)

        /**
         * This device's ([own]) part: it won if the winning detection is its own, didn't hear if none
         * of [ids] is its own, and had a near miss if all it reported were near misses.
         */
        fun role(own: String, winnerId: String, ids: List<String>, isNear: (String) -> Boolean): Role {
            if (winnerId.isNotEmpty() && deviceOf(winnerId) == own) return Role.WON
            val mine = ids.filter { deviceOf(it) == own }
            return when {
                mine.isEmpty() -> Role.DID_NOT_HEAR
                mine.all(isNear) -> Role.NEAR_MISS
                else -> Role.LOST
            }
        }

        /** The master's view of a decision it made among [contenders] (decision null: nobody answers). */
        fun ofDecision(own: String, contenders: List<WakeWordArbiter.Contender>, decision: WakeWordArbiter.Decision?): WakeVote {
            val winnerId = decision?.winnerId.orEmpty()
            val near = contenders.filter { it.near }.map { it.id }.toSet()
            return WakeVote(
                winner = decision?.winner?.sender.orEmpty(),
                role = role(own, winnerId, contenders.map { it.id }, near::contains),
                rule = decision?.rule?.key ?: RULE_NO_WINNER,
                wakeWord = contenders.firstNotNullOfOrNull { it.wakeWord },
                contenders = sorted(contenders.map {
                    Entry(it.sender, it.levelDb?.let(::round1), round2(it.score), it.responding, it.near, it.id == winnerId)
                }),
                master = true,
            )
        }

        /**
         * Another device's view, from the decision message: [detail] is [wireDetail] as received
         * (null from an older master), in the order of [ids]. [ownNear] says whether a detection of
         * this device's own was a near miss, for when the message doesn't.
         */
        fun ofMessage(
            own: String,
            winnerId: String,
            ids: List<String>,
            rule: String?,
            wakeWord: String?,
            detail: List<List<Float?>>?,
            ownNear: (String) -> Boolean,
        ): WakeVote {
            val usable = detail?.takeIf { it.size == ids.size && it.all { d -> d.size >= 3 } }
            val entries = usable?.mapIndexed { i, d ->
                val flags = d[2]?.toInt() ?: 0
                Entry(deviceOf(ids[i]), d[0], d[1], flags and FLAG_RESPONDING != 0, flags and FLAG_NEAR != 0, ids[i] == winnerId)
            }.orEmpty()
            val nearIds = usable?.let { ids.filterIndexed { i, _ -> entries[i].near }.toSet() }
            return WakeVote(
                winner = if (winnerId.isEmpty()) "" else deviceOf(winnerId),
                role = role(own, winnerId, ids) { id -> nearIds?.contains(id) ?: ownNear(id) },
                rule = rule ?: if (winnerId.isEmpty()) RULE_NO_WINNER else RULE_UNKNOWN,
                wakeWord = wakeWord,
                contenders = sorted(entries),
                master = false,
            )
        }

        /** A device that answered without a vote ([rule] says why): it is the only contender. */
        fun solo(own: String, rule: String, wakeWord: String?, score: Float, levelDb: Float?, responding: Boolean) = WakeVote(
            winner = own,
            role = Role.WON,
            rule = rule,
            wakeWord = wakeWord,
            contenders = listOf(Entry(own, levelDb?.let(::round1), round2(score), responding, near = false, winner = true)),
            master = false,
        )

        /**
         * What the decision message carries about each contender, in the order of their ids: level
         * (dB, null if it gave none), score and flags ([FLAG_RESPONDING], [FLAG_NEAR]). Kept this
         * short, with the device left to the id, so a decision still fits in one datagram.
         */
        fun wireDetail(contenders: List<WakeWordArbiter.Contender>): List<List<Float?>> = contenders.map {
            val flags = (if (it.responding) FLAG_RESPONDING else 0) or (if (it.near) FLAG_NEAR else 0)
            listOf(it.levelDb?.let(::round1), round2(it.score), flags.toFloat())
        }

        private fun sorted(entries: List<Entry>) =
            entries.sortedWith(compareByDescending<Entry> { it.winner }.thenBy { it.near }
                .thenByDescending { it.score ?: -1f }).distinctBy { it.device }
                .sortedWith(compareByDescending<Entry> { it.levelDb ?: Float.NEGATIVE_INFINITY }.thenBy { it.device })

        private fun round1(value: Float) = (value * 10).roundToInt() / 10f
        private fun round2(value: Float) = (value * 100).roundToInt() / 100f
    }
}
