package org.experimentalmachines.execuserve.engine

/**
 * The files a compiled model needs. A `.pte` carries a graph and no tokenizer, so both are
 * always named together; handing a model the wrong tokenizer produces fluent nonsense
 * rather than an error.
 *
 * @property backend the delegate the file was exported for, when the install recorded it
 * (`xnnpack`, `vulkan`, `qnn`, `mtk`). An NPU file needs its own runner, which nothing in the
 * file's name can be trusted to choose.
 * @property npu a MediaTek install's NPU half; [model] is then the CPU build that decodes.
 */
data class ModelFiles(val model: String, val tokenizer: String, val backend: String? = null, val npu: NpuFiles? = null)

/** The compiled NPU chunks, the embedding table they read, and the runner's options as JSON. */
data class NpuFiles(val chunks: List<String>, val embedding: String, val runnerOptions: String)

/**
 * What a model file says about itself before it is opened.
 *
 * @property contextLength the window it was exported with. The runtime cannot resize it.
 * @property prefillLength the most tokens one prefill call may carry; a call of exactly this
 * many fails on the 1.4.0 runtime, so the engine stays under it.
 * @property stateResetAtZero whether the graph clears its recurrent state at position zero.
 * @property chunkedPrefill whether a long prompt has to be fed in pieces. True for the generic
 * text runner, which fails on a call of its full prefill chunk; false for a runner that splits
 * prompts into its own fixed blocks (Qualcomm's: 128 tokens), where pieces cut anywhere else
 * each pay for a padded block and halve its prefill rate (measured 1,180 against 2,190 tok/s).
 */
data class ModelFacts(val contextLength: Int?, val prefillLength: Int? = null, val stateResetAtZero: Boolean? = null, val chunkedPrefill: Boolean = true)

/**
 * What one `generate` call measured. Zero means the runtime did not say.
 *
 * @property promptTokens the tokens of this call's own text.
 * @property generatedTokens every token sampled, the first included, by the runtime's own count.
 */
data class RuntimeOutcome(val promptTokens: Int = 0, val generatedTokens: Int = 0, val prefillMs: Long = 0, val decodeMs: Long = 0)

/** A failure the runtime reported, as text a person can act on. */
open class RuntimeFailure(message: String, cause: Throwable? = null) : Exception(message, cause)

/** The one failure a full window produces. */
class ContextOverflow(message: String) : RuntimeFailure(message)

/**
 * An inference backend: the ExecuTorch AAR on Android today, the Apple frameworks on iOS
 * later, a Vulkan or NPU build of the same, or a script in tests.
 */
interface LlmRuntime {
    /** A stable name for logs and `/v1/models`, e.g. `executorch-xnnpack`. */
    val id: String

    /** Maximum safely resident sessions under the current runtime configuration. */
    val maxResidentModels: Int get() = Int.MAX_VALUE

    /**
     * Whether this runtime's tokenizer writes the model's BOS itself. The ExecuTorch 1.4.0
     * Android runner never does, so the engine writes the family's BOS into the text.
     */
    fun tokenizerAddsBos(files: ModelFiles): Boolean

    /**
     * Why [files] cannot be a model at all, from a look at the file alone, or null. Asked before
     * another model is unloaded to make room: a damaged download must not cost a working one.
     */
    fun unusable(files: ModelFiles): String? = null

    /** Reads [ModelFacts] without opening the model for generation. Throws if unreadable. */
    fun probe(files: ModelFiles): ModelFacts

    /**
     * Opens the model. Blocking; called only on the compute lane. [family] is the installed
     * entry's chat-template family (`lfm2.5`, ...) when it has one: catalog installs name every
     * file `model.pte`, so the file name alone cannot say what the model is.
     */
    fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession

    /**
     * CPU threads for models opened from now on; 0 leaves the choice to the runtime. A
     * runtime without such a knob ignores it.
     */
    var threads: Int
        get() = 0
        set(@Suppress("UNUSED_PARAMETER") value) = Unit

    /** The threads the runtime computes with now, when it can say; null when it cannot. */
    fun activeThreads(): Int? = null

    /** Memory the system could still give before it counts itself as short, below zero when it is; null when it cannot say. */
    fun spareBytes(): Long? = null
}

/** A model in memory: a [SharedSession] that serves many conversations at once, or an [LlmSession] that holds one. */
sealed interface ModelSession : AutoCloseable

/**
 * A model that advances any number of conversations in one forward pass.
 *
 * It keeps no conversation of its own. What a conversation has read lives in pages of
 * [pageTokens] tokens, and in a state for models that also remember their last inputs; every
 * [step] is told which pages and state belong to which tokens. Who gets a step, what is kept
 * and what is shared is the engine's business ([PagePool], [SharedBatch]), so all of it can be
 * tested without a model. Not thread-safe: called only from the compute lane.
 */
interface SharedSession : ModelSession {
    val pageTokens: Int
    val pageBytes: Long

    /** The size of one state, or zero for a model whose pages are all it remembers. */
    val stateBytes: Long

    /** The most tokens, and the most next tokens, one [step] can compute. */
    val maxStepTokens: Int
    val maxStepPicks: Int

    /** Tokens that end a text, whatever the chat template says. */
    val endTokens: Set<Int>

    /** [text] as tokens, special tokens recognised, nothing added. */
    fun encode(text: String): IntArray

    /** What [token] adds to a text after [previous], in bytes: a character may span several tokens. */
    fun decode(previous: Int, token: Int): ByteArray

    fun newPage(): Int

    fun freePage(page: Int)

    /** A state that has seen nothing. */
    fun newState(): Int

    fun copyState(from: Int, to: Int)

    fun freeState(state: Int)

    /**
     * Computes every run in one pass and returns the next token of each run that has a [StepRun.pick], in order, or
     * [NOT_A_NUMBER] for one whose result is none. Throws only when the whole step went wrong.
     */
    fun step(runs: List<StepRun>): IntArray

    companion object {
        const val NOT_A_NUMBER = -1
    }
}

/**
 * Consecutive tokens of one conversation in a step.
 *
 * @property position of the first of [tokens]; [pages] cover everything before it and all of them.
 * @property state the conversation's own, moved on by the step; -1 when the model has none.
 * @property keepAfter how many of [tokens] to have read when the state is copied to [keepIn]; 0 for no copy.
 */
class StepRun(
    val tokens: IntArray,
    val position: Int,
    val pages: IntArray,
    val state: Int = -1,
    val pick: Pick? = null,
    val keepAfter: Int = 0,
    val keepIn: Int = -1,
)

/** How to choose the token after a run. [coin] is uniform in [0, 1), so that the choice does not depend on who shares the step. */
class Pick(val temperature: Float, val coin: Float)

/**
 * One loaded model: one KV cache, one sequence. Exports made for the ExecuTorch runner, and
 * every GPU and NPU build, are of this kind.
 *
 * Not thread-safe, and never called from more than one thread at a time: the engine calls
 * it only from its compute lane. [stop] is called only from inside [generate]'s callback,
 * on that same lane, so it can only ever reach the generation that is running.
 */
interface LlmSession : ModelSession {

    /** Appends [text] at the current position without generating. Not interruptible. */
    fun prefill(text: String)

    /**
     * Appends [text] and generates until the model ends, [stop] is called from [onToken],
     * or the window is full. [text] must not be empty.
     *
     * @throws ContextOverflow when the window fills before or while generating.
     */
    fun generate(text: String, temperature: Float, onToken: (String) -> Unit): RuntimeOutcome

    /**
     * How many tokens the runtime held when the last [generate] had read its text and written
     * nothing: the cached ones, everything fed by [prefill] and the text itself, as the
     * tokenizer counted them. Null from a runtime that does not say.
     */
    val promptEnd: Int? get() = null

    /**
     * Back to position zero with no state from any earlier prompt, including recurrent
     * state the runner itself does not clear (the binding reopens the file when it must).
     */
    fun reset()

    /** Ends the running [generate]. Called only from its callback. */
    fun stop()
}
