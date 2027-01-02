package org.experimentalmachines.execuserve.engine

/**
 * How much of the phone's time each client had lately, and what that leaves of a limit.
 *
 * A limit is an allowance of so many milliseconds an hour that refills all the time and never
 * holds more than an hour's worth. What is left is worked out again from the runs each time it
 * is asked, so a restart and a change of limit need nothing of their own: the run history is
 * the only record. See docs/superpowers/specs/2026-12-28-client-limits-design.md.
 *
 * Not thread-safe; the engine keeps its own under its lock.
 */
class PhoneTime(past: List<JobRecord> = emptyList()) {
    private class Use(var endedAtMs: Long, var ms: Long, val shared: Boolean) {
        val beganAtMs = endedAtMs
    }

    private val uses = HashMap<String, ArrayDeque<Use>>()

    init {
        past.sortedBy { it.finishedAtMs }.forEach { if (it.laneMs > 0) charge(it.clientId, it.finishedAtMs, it.laneMs, shared = it.phoneMs != null) }
    }

    /** Adds a run that took [ms] of the phone's time, ending at [endedAtMs]: all of it, or its part of steps [shared] with others. */
    fun charge(clientId: String, endedAtMs: Long, ms: Long, shared: Boolean = false) {
        if (shared && ms <= 0) return
        val own = uses.getOrPut(clientId) { ArrayDeque() }
        while (own.isNotEmpty() && endedAtMs - own.first().endedAtMs > KEPT_MS) own.removeFirst()
        // Shared steps are charged as they go: ten seconds of them are one entry, not one for each.
        own.lastOrNull()?.takeIf { shared && it.shared && endedAtMs - it.beganAtMs < TOGETHER_MS }?.let {
            it.endedAtMs = endedAtMs
            it.ms += ms
            return
        }
        own.addLast(Use(endedAtMs, if (shared) ms else ms.coerceAtLeast(MIN_CHARGE_MS), shared))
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
        /** A run that had the phone to itself is never free: a stream of one-token pings throws away other clients' caches. */
        const val MIN_CHARGE_MS = 1_000L
        const val TOGETHER_MS = 10_000L

        // shortcut: a run older than this no longer counts, enough for the longest request the
        // settings allow (2 hours) on a limit of 5 minutes an hour; raise it with either.
        const val KEPT_MS = 48 * Units.MS_PER_HOUR
    }
}
