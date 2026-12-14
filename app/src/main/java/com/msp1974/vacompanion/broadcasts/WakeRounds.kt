package com.msp1974.vacompanion.broadcasts

import com.msp1974.vacompanion.broadcasts.WakeWordArbiter.Contender

/** Keep intake, the deadline and the late verdict on the same lock.
 * Only the transport sends messages, outside this lock. An expired timer may
 * never take a replacement round, even after a master change or an app stall.
 */
internal class WakeRounds(private val arbiter: WakeWordArbiter = WakeWordArbiter()) {
    class Round(val key: String) {
        val reports = mutableListOf<Contender>()
    }

    class Arrival(val round: Round? = null, val open: Boolean = false, val full: Boolean = false,
                  val late: String? = null)

    class Result(val reports: List<Contender>, val decision: WakeWordArbiter.Decision?)

    private val pending = mutableMapOf<String, Round>()

    @Synchronized
    fun collect(group: String, detection: Contender, everyone: (List<Contender>) -> Boolean): Arrival {
        val current = pending[group]
        if (current == null) arbiter.lateVerdict(group)?.let { return Arrival(late = it) }
        val round = current ?: Round(group).also { pending[group] = it }
        if (round.reports.none { it.id == detection.id }) round.reports.add(detection)
        return Arrival(round, current == null, everyone(round.reports))
    }

    @Synchronized
    fun finish(round: Round): Result? {
        if (pending[round.key] !== round) return null
        val reports = round.reports.toList()
        val decision = arbiter.decide(round.key, reports)
        pending.remove(round.key)
        return Result(reports, decision)
    }
}
