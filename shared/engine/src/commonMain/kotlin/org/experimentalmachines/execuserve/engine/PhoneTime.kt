package org.experimentalmachines.execuserve.engine

/**
 * How long each client held the one lane lately, and what that leaves of a limit.
 *
 * A limit is an allowance of so many milliseconds an hour that refills all the time and never
 * holds more than an hour's worth. What is left is worked out again from the runs each time it
 * is asked, so a restart and a change of limit need nothing of their own: the run history is
 * the only record. See docs/superpowers/specs/2026-12-28-client-limits-design.md.
 *
 * Not thread-safe; the engine keeps its own under its lock.
 */
class PhoneTime(past: List<JobRecord> = emptyList()) {
    private class Use(val endedAtMs: Long, val ms: Long)

    private val uses = HashMap<String, ArrayDeque<Use>>()

    init {
        past.sortedBy { it.finishedAtMs }.forEach { if (it.laneMs > 0) charge(it.clientId, it.finishedAtMs, it.laneMs) }
    }

    /** Adds a run that held the lane for [ms], ending at [endedAtMs]. */
    fun charge(clientId: String, endedAtMs: Long, ms: Long) {
        val own = uses.getOrPut(clientId) { ArrayDeque() }
        while (own.isNotEmpty() && endedAtMs - own.first().endedAtMs > KEPT_MS) own.removeFirst()
        own.addLast(Use(endedAtMs, ms.coerceAtLeast(MIN_CHARGE_MS)))
    }

    /** What is left of [hourlyMs] at [now]: the whole of it at most, below zero after a run that outlasted it. */
    fun leftMs(clientId: String, hourlyMs: Long, now: Long): Long {
        var used = 0.0
        var at = 0L
        fun refillTo(time: Long) {
            used = (used - (time - at).coerceAtLeast(0) * (hourlyMs.toDouble() / Units.MS_PER_HOUR)).coerceAtLeast(0.0)
            at = time
        }
        uses[clientId].orEmpty().forEach { use ->
            refillTo(use.endedAtMs)
            used += use.ms
        }
        refillTo(now)
        return hourlyMs - kotlin.math.ceil(used).toLong()
    }

    /** How long until something is left again, or zero when something is. */
    fun waitMs(clientId: String, hourlyMs: Long, now: Long): Long {
        val left = leftMs(clientId, hourlyMs, now)
        return if (left > 0) 0 else kotlin.math.ceil((1 - left) * (Units.MS_PER_HOUR.toDouble() / hourlyMs)).toLong()
    }

    private companion object {
        /** A run is never free: a stream of one-token pings throws away other clients' caches. */
        const val MIN_CHARGE_MS = 1_000L

        // shortcut: a run older than this no longer counts, enough for the longest request the
        // settings allow (2 hours) on a limit of 5 minutes an hour; raise it with either.
        const val KEPT_MS = 48 * Units.MS_PER_HOUR
    }
}
