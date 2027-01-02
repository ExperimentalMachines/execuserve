package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.consumeEach
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.experimentalmachines.execuserve.prompt.ChatMessage
import org.experimentalmachines.execuserve.prompt.ChatRole
import org.experimentalmachines.execuserve.testing.FakeSharedRuntime
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.AfterTest
import kotlin.test.assertEquals

/** A model that serves many, or two, on a clock that only their steps move. */
abstract class SharedBatchFixture {
    internal val lane = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
    internal val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    internal val time = AtomicLong(1_000_000)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        lane.close()
    }

    internal val model = ModelEntry("m", ModelFiles("/m.pte", "/m.json"), family = "lfm2.5")

    /** Answers with the last question, letter by letter backwards: long, and different for everyone. */
    internal fun answer(prompt: String) = "Reply to " + prompt.substringAfterLast("<|im_start|>user\n").substringBefore("<|im_end|>").reversed()

    internal fun runtime(
        stateful: Boolean = false,
        window: Int = 4096,
        picks: Int = 64,
        reply: (String) -> String = ::answer,
        onEncode: (String) -> Unit = {
        },
        onStep: (Int) -> Unit = {},
    ) = FakeSharedRuntime(
        window = window,
        stateful = stateful,
        picksAtOnce = picks,
        // 20 ms a step and 2 ms a token: 90 tokens fit in 200 ms.
        onStep = {
            time.addAndGet(20L + 2 * it)
            onStep(it)
        },
        onEncode = onEncode,
        reply = reply,
    )

    internal val env = MutableStateFlow(Environment())

    internal val second = ModelEntry("n", ModelFiles("/n.pte", "/n.json"), family = "lfm2.5")

    /** One whose name says that it serves many, so that it may be opened beside a busy one. */
    internal val shared = ModelEntry("s-shared", ModelFiles("/s.pte", "/s.json"), family = "lfm2.5")

    internal fun engine(runtime: FakeSharedRuntime, config: EngineConfig = EngineConfig()) =
        Engine(runtime, StaticModelSource(listOf(model, second, shared)), lane, scope, config, env, clock = { time.get() }).also { it.start() }

    internal fun ask(client: String, vararg turns: String, maxTokens: Int? = null) = GenerationRequest(
        model = "m",
        input = PromptInput.Chat(turns.mapIndexed { index, text -> ChatMessage.text(if (index % 2 == 0) ChatRole.USER else ChatRole.ASSISTANT, text) }),
        maxTokens = maxTokens,
        client = ClientId(client, client),
    )

    internal suspend fun Job.end(): JobEvent {
        stream.consumeEach { }
        return outcome.await()
    }

    internal suspend fun Engine.reply(request: GenerationRequest): GenerationResult = when (val end = submit(request).end()) {
        is JobEvent.Finished -> end.result
        else -> error("$end")
    }

    internal open inner class Ends : SharedBatch.Listener {
        val owners = ArrayList<String>()

        override fun started(sequence: SharedBatch.Sequence) = Unit

        override fun finished(sequence: SharedBatch.Sequence) {
            sequence.pipeline.finish()
            assertEquals(answer(sequence.text), sequence.pipeline.content.toString())
            owners += sequence.owner
        }

        override fun failed(sequence: SharedBatch.Sequence, kind: FailureKind, message: String): Unit = error("$kind $message")
    }

    internal fun batch(runtime: FakeSharedRuntime, budget: PageBudget, listener: SharedBatch.Listener): SharedBatch {
        val session = runtime.open(model.files, ModelFacts(4096), null) as FakeSharedRuntime.Session
        return SharedBatch(session, PagePool(session, budget), budget, 4096, { EngineConfig() }, { time.get() }, listener)
    }

    internal var asked = 0

    internal fun SharedBatch.ask(client: String, question: String, sentAt: Long = time.get()): SharedBatch.Sequence {
        val text = "<|im_start|>user\n$question<|im_end|>\n<|im_start|>assistant\n"
        val job = Job("${asked++}", this@SharedBatchFixture.ask(client, question), model, PreparedPrompt(text, true, null, false, false), sentAt, 4096)
        return SharedBatch.Sequence(job, text, false, session.encode(text), TokenPipeline(listOf("<|im_end|>"), emptyList(), 4096, false, false), 0f)
            .also(::add)
    }

    internal fun test(block: suspend CoroutineScope.() -> Unit) = runBlocking { withTimeout(30_000) { block() } }

    internal fun long(length: Int) = kotlin.random.Random(length).let { random -> String(CharArray(length) { 'a' + random.nextInt(26) }) }

    internal fun question(of: Int) = "question $of " + "about something ".repeat(of % 7) + "?"
}
