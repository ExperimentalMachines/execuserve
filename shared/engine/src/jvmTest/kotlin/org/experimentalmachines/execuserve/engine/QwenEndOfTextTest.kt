package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.experimentalmachines.execuserve.prompt.ChatMessage
import org.experimentalmachines.execuserve.prompt.ChatRole
import org.experimentalmachines.execuserve.testing.FakeRuntime
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Qwen ends text with `<|endoftext|>` as well as its turn with `<|im_end|>`. Qwen3 0.6B was seen
 * ending a thought that way on an emulator (2026-11-27), and the literal text reached the reasoning.
 */
class QwenEndOfTextTest {
    private val laneExecutor = Executors.newSingleThreadExecutor { Thread(it, "lane") }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        laneExecutor.shutdownNow()
    }

    private fun engine(runtime: FakeRuntime) = Engine(
        runtime,
        StaticModelSource(listOf(ModelEntry("qwen", ModelFiles("/models/qwen.pte", "/models/qwen.json"), family = "qwen3", contextLength = 4096))),
        laneExecutor.asCoroutineDispatcher(),
        scope,
    ).also { it.start() }

    private fun chat(vararg turns: Pair<ChatRole, String>, thinking: Boolean = false) = GenerationRequest(
        model = "qwen",
        input = PromptInput.Chat(turns.map { (role, text) -> ChatMessage.text(role, text) }, emptyList(), thinking),
        client = ClientId("c1", "c1"),
    )

    private class Run(val content: String, val reasoning: String, val result: GenerationResult)

    private suspend fun Job.run(): Run {
        val deltas = mutableListOf<JobEvent.Delta>()
        for (event in stream) if (event is JobEvent.Delta) deltas += event
        val result = (outcome.await() as JobEvent.Finished).result
        return Run(deltas.joinToString("") { it.content }, deltas.joinToString("") { it.reasoning }, result)
    }

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test
    fun itEndsAThoughtAndIsNeverShown() = test {
        val runtime = FakeRuntime(reply = { listOf("<think>", "\nThe capital", " is Paris.", "<|endo", "ftext|>") })
        val run = engine(runtime).submit(chat(ChatRole.USER to "Q", thinking = true)).run()
        assertEquals("The capital is Paris.", run.reasoning)
        assertEquals("", run.content)
        assertEquals(FinishReason.STOP, run.result.finishReason)
        assertFalse("endoftext" in run.reasoning + run.result.reasoning)
    }

    @Test
    fun itStopsTheRuntimeAndKeepsTheCache() = test {
        // A fragment after the marker: the reply must stop there, not when the runtime runs out.
        val runtime = FakeRuntime(reply = { listOf("Paris", "<|endoftext|>", " and more") })
        val engine = engine(runtime)
        val first = engine.submit(chat(ChatRole.USER to "Capital of France?")).run()
        assertEquals("Paris", first.content)
        assertEquals(FinishReason.STOP, first.result.finishReason)
        // The runtime stopped at the marker: it holds the reply, and neither the marker nor what followed.
        val held = runtime.sessions.single().held.toString()
        assertTrue(held.endsWith("Paris"), held)
        // The marker came alone, so the runtime holds the turn and the next one continues it.
        runtime.log.clear()
        val next = chat(ChatRole.USER to "Capital of France?", ChatRole.ASSISTANT to "Paris", ChatRole.USER to "And Japan?")
        val second = engine.submit(next).run()
        val generate = runtime.log.single { it.startsWith("generate ") }.removePrefix("generate ")
        assertTrue(generate.startsWith("<|im_end|>"), generate)
        assertFalse("reset" in runtime.log)
        assertTrue(second.result.cachedTokens > 0)
    }
}
