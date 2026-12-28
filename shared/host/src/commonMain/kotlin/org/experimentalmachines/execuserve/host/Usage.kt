package org.experimentalmachines.execuserve.host

import org.experimentalmachines.execuserve.engine.JobRecord

/**
 * The figures of a set of finished requests: what the Requests screen shows for a period, and
 * for each bar of its chart. Medians, because one request that waited for a load would move a
 * mean; null where no request measured the thing.
 */
class Usage(val runs: List<JobRecord>) {
    val completed: Int = runs.count { it.finish != null }

    /** Failed, refused, cancelled, or left by its client. */
    val notCompleted: Int get() = runs.size - completed

    val firstTokenMs: Long? = median(runs.filter { it.firstTokenMs > 0 }.map { it.firstTokenMs.toDouble() })?.toLong()

    val decodeTokensPerSecond: Double? = median(runs.map { it.decodeTokensPerSecond }.filter { it > 0 })

    /** Of every prompt token, the share that was in memory already, from 0 to 1. */
    val cachedShare: Double? = runs.sumOf {
        it.promptTokens.toLong()
    }.takeIf { it > 0 }?.let { all -> runs.sumOf { it.cachedTokens.toLong() } / all.toDouble() }

    /** How long the requests held the phone, which is what a key's phone time limit counts. */
    val laneMs: Long = runs.sumOf { it.laneMs }

    companion object {
        /** [runs] split at [starts] (ascending): the first slot begins at the first of them, the last has no end. */
        fun over(runs: List<JobRecord>, starts: List<Long>): List<Usage> {
            val slots = runs.filter { it.finishedAtMs >= starts.first() }.groupBy { run -> starts.indexOfLast { it <= run.finishedAtMs } }
            return starts.indices.map { Usage(slots[it].orEmpty()) }
        }

        /** Each client's share, the one that held the phone longest first, under its latest name. */
        fun byClient(runs: List<JobRecord>): List<Pair<String, Usage>> = runs.groupBy { it.clientId.ifEmpty { it.client } }.values
            .map { its -> its.maxBy { it.finishedAtMs }.client to Usage(its) }
            .sortedByDescending { it.second.laneMs }

        private fun median(values: List<Double>): Double? {
            if (values.isEmpty()) return null
            val sorted = values.sorted()
            val middle = sorted.size / 2
            return if (sorted.size % 2 == 1) sorted[middle] else (sorted[middle - 1] + sorted[middle]) / 2
        }
    }
}
