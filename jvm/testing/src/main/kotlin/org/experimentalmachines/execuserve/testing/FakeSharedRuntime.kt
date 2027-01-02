package org.experimentalmachines.execuserve.testing

import org.experimentalmachines.execuserve.engine.LlmRuntime
import org.experimentalmachines.execuserve.engine.ModelFacts
import org.experimentalmachines.execuserve.engine.ModelFiles
import org.experimentalmachines.execuserve.engine.ModelSession
import org.experimentalmachines.execuserve.engine.RuntimeFailure
import org.experimentalmachines.execuserve.engine.SharedSession
import org.experimentalmachines.execuserve.engine.StepRun
import java.util.concurrent.CopyOnWriteArrayList

/**
 * A model that serves many conversations at once and remembers nothing outside the pages and
 * states it is handed, as the native one does. Its next token follows from the text it reads
 * back through them, so a conversation given another's page, a stale one or a wrong state
 * answers something else, or fails.
 *
 * One character is one token; a tag such as `<|im_end|>` is one too. A reply can hold [NO_TEXT], a token that has no
 * text, and [NO_NUMBER], where the model computes something that is not a number.
 */
class FakeSharedRuntime(
    private val window: Int = 4096,
    /** Whether the model also has a state, as LFM2 does. */
    private val stateful: Boolean = false,
    private val picksAtOnce: Int = 64,
    private val tokensAtOnce: Int = 256,
    private val bytesOfPage: Long = PAGE_BYTES,
    /** Called with every step's tokens, to let time pass. */
    private val onStep: (tokens: Int) -> Unit = {},
    /** Called with every text before it is turned into tokens, likewise. */
    private val onEncode: (text: String) -> Unit = {},
    private val reply: (prompt: String) -> String,
) : LlmRuntime {
    override val id = "fake-shared"

    val sessions: MutableList<Session> = CopyOnWriteArrayList()

    override fun tokenizerAddsBos(files: ModelFiles) = true

    override fun probe(files: ModelFiles) = ModelFacts(window)

    override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession = Session().also { sessions += it }

    inner class Session : SharedSession {
        override val pageTokens = PAGE
        override val pageBytes = bytesOfPage
        override val stateBytes = if (stateful) bytesOfPage * 3 / 2 else 0
        override val maxStepTokens = tokensAtOnce
        override val maxStepPicks = picksAtOnce
        override val endTokens = setOf(END)

        val pages = HashMap<Int, IntArray>()
        val states = HashMap<Int, Int>()
        private var ids = 0

        /** For each step, how many tokens each conversation in it had. */
        val steps: MutableList<List<Int>> = CopyOnWriteArrayList()

        @Volatile var closed = false

        override fun encode(text: String): IntArray {
            onEncode(text)
            return Regex("<\\|[a-z_]+\\|>|[\\s\\S]").findAll(text)
                .map { if (it.value.length > 1) TAGS.indexOf(it.value) + FIRST_TAG else it.value[0].code }
                .toList().toIntArray()
        }

        override fun decode(previous: Int, token: Int): ByteArray =
            if (token == NO_TEXT.code) throw RuntimeFailure("no text for this token") else text(token).encodeToByteArray()

        private fun text(token: Int) = if (token >= FIRST_TAG) TAGS[token - FIRST_TAG] else token.toChar().toString()

        override fun newPage(): Int = ids++.also { pages[it] = IntArray(PAGE) { UNSET } }

        override fun freePage(page: Int) {
            checkNotNull(pages.remove(page)) { "page $page freed twice" }
        }

        override fun newState(): Int = ids++.also { states[it] = IntArray(0).contentHashCode() }

        override fun copyState(from: Int, to: Int) {
            check(to in states)
            states[to] = states.getValue(from)
        }

        override fun freeState(state: Int) {
            checkNotNull(states.remove(state)) { "state $state freed twice" }
        }

        override fun step(runs: List<StepRun>): IntArray {
            check(!closed)
            check(runs.sumOf { it.tokens.size } <= tokensAtOnce && runs.count { it.pick != null } <= picksAtOnce) { "the step is too large" }
            steps += runs.map { it.tokens.size }
            onStep(runs.sumOf { it.tokens.size })
            for (run in runs) {
                run.tokens.forEachIndexed { index, token ->
                    val at = run.position + index
                    val page = pages.getValue(run.pages[at / PAGE])
                    check(page[at % PAGE] == UNSET || page[at % PAGE] == token) { "a page in use was written over" }
                    page[at % PAGE] = token
                }
            }
            return runs.mapNotNull { run ->
                val held = IntArray(run.position + run.tokens.size) { pages.getValue(run.pages[it / PAGE])[it % PAGE] }
                check(held.none { it == UNSET }) { "a page was read before it was written" }
                if (stateful) {
                    check(states.getValue(run.state) == held.copyOf(run.position).contentHashCode()) { "the state is of another text" }
                    if (run.keepAfter > 0) states[run.keepIn] = held.copyOf(run.position + run.keepAfter).contentHashCode()
                    states[run.state] = held.contentHashCode()
                }
                run.pick?.let { next(held.joinToString("") { text(it) }) }
            }.toIntArray()
        }

        private fun next(text: String): Int {
            val begin = text.lastIndexOf(OPENER) + OPENER.length
            val written = text.length - begin
            val next = reply(text.substring(0, begin)).getOrNull(written)
            return if (next == NO_NUMBER) SharedSession.NOT_A_NUMBER else next?.code ?: END
        }

        override fun close() {
            closed = true
        }
    }

    companion object {
        const val PAGE = 16
        const val PAGE_BYTES = 1_000L
        const val NO_TEXT = '\uE000'
        const val NO_NUMBER = '\uE001'
        private const val UNSET = -1
        private const val FIRST_TAG = 0x20000
        private val TAGS = listOf("<|im_end|>", "<|im_start|>", "<|startoftext|>")
        private const val END = FIRST_TAG
        private const val OPENER = "<|im_start|>assistant\n"
    }
}
