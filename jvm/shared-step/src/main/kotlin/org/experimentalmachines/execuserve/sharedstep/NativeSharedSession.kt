package org.experimentalmachines.execuserve.sharedstep

import org.experimentalmachines.execuserve.engine.RuntimeFailure
import org.experimentalmachines.execuserve.engine.SharedSession
import org.experimentalmachines.execuserve.engine.StepRun

/**
 * A shared-step export (tools/executorch/shared) in memory, computed by `libexecuserve_shared`.
 *
 * @param threads for every session of the process, 0 for what is fastest on this phone
 * (threads_for in shared_step.h). Those already open have bound the pool, so it changes only when
 * none is.
 * @param mark see [SharedStepRuntime].
 * @throws RuntimeFailure when the file is of another kind or damaged.
 */
class NativeSharedSession(private val model: String, tokenizer: String, threads: Int = 0, private val mark: (String?) -> Unit = {}) : SharedSession {
    private var handle = synchronized(Companion) {
        marked { failing { Native.open(model, tokenizer, if (sessions == 0) threads else KEEP) } }.also { sessions++ }
    }
    private val facts = Native.facts(handle).also { Companion.threads = it[5].toInt() }

    override val pageTokens = facts[0].toInt()
    override val pageBytes = facts[1]
    override val stateBytes = facts[2]
    override val maxStepTokens = facts[3].toInt()
    override val maxStepPicks = facts[4].toInt()
    override val endTokens = Native.endTokens(handle).toSet()

    override fun encode(text: String): IntArray = failing { Native.encode(open(), text.encodeToByteArray()) }

    override fun decode(previous: Int, token: Int): ByteArray = failing { Native.decode(open(), previous, token) }

    override fun newPage(): Int = failing { Native.newPage(open()) }

    override fun freePage(page: Int) = Native.freePage(open(), page)

    override fun newState(): Int = failing { Native.newState(open()) }

    override fun copyState(from: Int, to: Int) = failing { Native.copyState(open(), from, to) }

    override fun freeState(state: Int) = Native.freeState(open(), state)

    override fun step(runs: List<StepRun>): IntArray {
        val tokens = IntArray(runs.sumOf { it.tokens.size })
        val pages = IntArray(runs.sumOf { it.pages.size })
        val shape = IntArray(runs.size * Native.RUN_FIELDS)
        val picks = FloatArray(runs.size * Native.PICK_FIELDS)
        var token = 0
        var page = 0
        runs.forEachIndexed { index, run ->
            run.tokens.copyInto(tokens, token)
            run.pages.copyInto(pages, page)
            intArrayOf(run.tokens.size, run.position, run.pages.size, run.state, run.keepAfter, run.keepIn).copyInto(shape, index * Native.RUN_FIELDS)
            // A negative coin: no token wanted.
            floatArrayOf(run.pick?.temperature ?: 0f, run.pick?.coin ?: -1f).copyInto(picks, index * Native.PICK_FIELDS)
            token += run.tokens.size
            page += run.pages.size
        }
        return marked { failing { Native.step(open(), tokens, pages, shape, picks) } }
    }

    override fun close() {
        if (handle == 0L) return
        Native.close(handle)
        handle = 0
        synchronized(Companion) { sessions-- }
    }

    private inline fun <T> marked(call: () -> T): T {
        mark(model)
        try {
            return call()
        } finally {
            mark(null)
        }
    }

    private fun open(): Long = handle.also { check(it != 0L) { "the model is closed" } }

    companion object {
        private var sessions = 0

        /** To the native side: the pool stays as the open sessions have it. */
        private const val KEEP = -1

        /** The CPU threads the steps run on, or zero before any model was opened. */
        @Volatile var threads = 0
            private set

        /** The longest text the model was made for, or null when [model] is not a shared-step export. */
        fun contextOf(model: String): Int? = failing { Native.contextOf(model) }.takeIf { it > 0 }

        private inline fun <T> failing(call: () -> T): T = try {
            call()
        } catch (failure: IllegalStateException) {
            throw RuntimeFailure(failure.message ?: "The runtime failed.", failure)
        }
    }
}

/** The C++ side, android/executorch/src/main/cpp/shared_jni.cpp. Every failure there arrives as an IllegalStateException. */
@Suppress("TooManyFunctions") // one for each entry point of the library
internal object Native {
    const val RUN_FIELDS = 6
    const val PICK_FIELDS = 2

    init {
        System.loadLibrary("execuserve_shared")
    }

    external fun contextOf(model: String): Int

    external fun open(model: String, tokenizer: String, threads: Int): Long

    external fun close(handle: Long)

    external fun facts(handle: Long): LongArray

    external fun endTokens(handle: Long): IntArray

    external fun encode(handle: Long, utf8: ByteArray): IntArray

    external fun decode(handle: Long, previous: Int, token: Int): ByteArray

    external fun newPage(handle: Long): Int

    external fun freePage(handle: Long, page: Int)

    external fun newState(handle: Long): Int

    external fun copyState(handle: Long, from: Int, to: Int)

    external fun freeState(handle: Long, state: Int)

    external fun step(handle: Long, tokens: IntArray, pages: IntArray, shape: IntArray, picks: FloatArray): IntArray
}
