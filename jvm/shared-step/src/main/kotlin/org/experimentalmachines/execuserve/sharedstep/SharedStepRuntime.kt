package org.experimentalmachines.execuserve.sharedstep

import org.experimentalmachines.execuserve.engine.LlmRuntime
import org.experimentalmachines.execuserve.engine.ModelFacts
import org.experimentalmachines.execuserve.engine.ModelFiles
import org.experimentalmachines.execuserve.engine.ModelSession
import org.experimentalmachines.execuserve.engine.RuntimeFailure

/**
 * Opens shared-step exports itself and leaves every other file, one-conversation exports and
 * GPU and NPU builds, to [others]. Only the file says which it is.
 *
 * @param spare what the system could still give, see [LlmRuntime.spareBytes].
 * @param mark told the file a native call is about to run, and null once it returned, so that
 * a process that dies in between can say which model it was.
 */
class SharedStepRuntime(private val others: LlmRuntime? = null, private val mark: (model: String?) -> Unit = {}, private val spare: () -> Long? = { null }) :
    LlmRuntime {
    override val id: String get() = others?.id ?: "executorch-xnnpack"
    override val maxResidentModels: Int get() = others?.maxResidentModels ?: Int.MAX_VALUE

    override var threads: Int = 0
        set(value) {
            field = value
            others?.threads = value
        }

    // The two kinds have a pool each, of the same size: whichever computes wakes its own.
    override fun activeThreads(): Int? = NativeSharedSession.threads.takeIf { it > 0 } ?: others?.activeThreads()

    override fun spareBytes(): Long? = spare()

    override fun tokenizerAddsBos(files: ModelFiles): Boolean = others?.tokenizerAddsBos(files) ?: false

    override fun unusable(files: ModelFiles): String? = others?.unusable(files)

    override fun probe(files: ModelFiles): ModelFacts = contextOf(files)?.let { ModelFacts(it) } ?: others(files).probe(files)

    override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession =
        if (contextOf(files) != null) NativeSharedSession(files.model, files.tokenizer, threads, mark) else others(files).open(files, facts, family)

    /** Only CPU files can be of this kind; an NPU install's chunks are not even programs this library reads. */
    private fun contextOf(files: ModelFiles): Int? {
        if (files.npu != null || files.backend !in setOf(null, "xnnpack")) return null
        mark(files.model)
        return try {
            NativeSharedSession.contextOf(files.model)
        } finally {
            mark(null)
        }
    }

    private fun others(files: ModelFiles) =
        others ?: throw RuntimeFailure("'${files.model.substringAfterLast('/')}' holds one conversation only; this server runs shared-step models.")
}
