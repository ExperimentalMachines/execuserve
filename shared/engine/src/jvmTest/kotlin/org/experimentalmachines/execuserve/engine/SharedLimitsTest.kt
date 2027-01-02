package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** What a key may take of a model that serves many, and what is written down of it. */
class SharedLimitsTest : SharedBatchFixture() {
    @Test
    fun aLimitedKeyCannotOverspendByAskingManyAtOnce() = test {
        val engine = engine(runtime(), EngineConfig(maxPerClient = 100))
        val hourly = 5_000L
        val key = ClientId("limited", "limited", hourlyMs = hourly)
        val ends = (0 until 40).map { async { runCatching { engine.submit(ask("limited", question(it)).copy(client = key)).end() } } }.awaitAll()
        val spent = engine.status.value.recent.filter { it.clientId == "limited" }.sumOf { it.laneMs }
        val longest = engine.status.value.recent.maxOf { it.laneMs }
        assertTrue(spent in hourly..hourly + 4 * longest, "$spent ms spent of $hourly, the longest one $longest")
        assertTrue(ends.any { (it.getOrNull() as? JobEvent.Failed)?.failure?.kind == FailureKind.OUT_OF_TIME }, "nobody was told")
        assertIs<JobEvent.Finished>(engine.submit(ask("free", question(1))).end())
        engine.stop(0)
    }

    @Test
    fun aKeyWhoseTimeIsUsedUpGoesOnWithOneReplyNotWithAllItHasBegun() = test {
        val engine = engine(runtime(reply = { if ("short" in it) "ok" else long(2_000) }), EngineConfig(maxPerClient = 100))
        // By what requests took so far, all of the long ones fit in the key's time.
        repeat(5) { engine.reply(ask("free", "short $it")) }
        val hourly = 5_000L
        val key = ClientId("limited", "limited", hourlyMs = hourly)
        val ends = (0 until 20).map { async { engine.submit(ask("limited", question(it)).copy(client = key)).end() } }.awaitAll()
        val spent = engine.status.value.recent.filter { it.clientId == "limited" }.map { it.laneMs }
        assertTrue(spent.sum() - spent.max() <= hourly + 2_000, "${spent.sum()} ms spent of $hourly, the longest one ${spent.max()}")
        val cut = ends.filterIsInstance<JobEvent.Finished>().filter { it.result.finishReason == FinishReason.LENGTH }
        assertTrue(cut.isNotEmpty() && cut.all { it.result.content.isNotEmpty() }, "what was written is lost: $ends")
        engine.stop(0)
    }

    @Test
    fun turningATextIntoTokensCountsEvenWhenItIsThenRefused() = test {
        val engine = engine(runtime(onEncode = { time.addAndGet(2_000) }))
        val key = ClientId("limited", "limited", hourlyMs = 5_000)
        val tooLong = ask("limited", "a".repeat(5_000)).copy(client = key)
        repeat(3) { assertEquals(FailureKind.CONTEXT_OVERFLOW, assertIs<JobEvent.Failed>(engine.submit(tooLong).end()).failure.kind) }
        // The last one is charged for just after its client was told.
        withTimeout(5_000) { while (engine.timeLeftMs(key)!! > 0) delay(5) }
        assertFailsWith<Refusal.OutOfTime> { engine.submit(tooLong) }
        engine.stop(0)
    }

    @Test
    fun theTextOfAllRequestsIsBoundedAndNoKeyMayFillIt() = test {
        val allAsked = java.util.concurrent.CountDownLatch(1)
        val engine = engine(runtime(onStep = { allAsked.await() }), EngineConfig(maxPromptChars = 1_600))
        suspend fun send(client: String) = engine.submit(ask(client, "x".repeat(300)))
        val begun = mutableListOf(send("busy"), send("busy"))
        assertFailsWith<Refusal.ClientLimit> { send("busy") }
        begun += send("other")
        allAsked.countDown()
        begun.forEach { assertIs<JobEvent.Finished>(it.end()) }
        engine.status.first { it.recent.size == 3 && it.admission == Admission.OPEN }
        // Their text no longer counts.
        assertIs<JobEvent.Finished>(send("busy").end())
        engine.stop(0)
    }

    @Test
    fun theTimeAModelTakesToOpenIsNotAlsoCountedAsWaiting() = test {
        val runtime = runtime()
        val slowToOpen = object : LlmRuntime by runtime {
            override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession =
                runtime.open(files, facts, family).also { time.addAndGet(3_000) }
        }
        // The second does not fit in the window, which shows only once the model is open.
        for ((text, outcome) in listOf(question(0) to null, "a".repeat(5_000) to FailureKind.CONTEXT_OVERFLOW)) {
            val engine = Engine(slowToOpen, StaticModelSource(listOf(model)), lane, scope, environment = env, clock = { time.get() }).also { it.start() }
            engine.submit(ask("client", text)).end()
            val run = engine.status.first { it.recent.isNotEmpty() }.recent.single()
            assertEquals(outcome, run.failure)
            assertEquals(0L to 3_000L, run.queueMs to run.loadMs)
            assertEquals(emptyList(), Metrics.discrepancies(run), run.toString())
            engine.stop(0)
        }
    }
}
