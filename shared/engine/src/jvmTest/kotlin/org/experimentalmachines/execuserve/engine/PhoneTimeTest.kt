package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.experimentalmachines.execuserve.prompt.ChatMessage
import org.experimentalmachines.execuserve.prompt.ChatRole
import org.experimentalmachines.execuserve.testing.FakeRuntime
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Limits per key and turns between keys: docs/superpowers/specs/2026-12-28-client-limits-design.md. */
class PhoneTimeTest {
    private val laneExecutor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val minute = Units.MS_PER_MINUTE

    @AfterTest
    fun tearDown() {
        scope.cancel()
        laneExecutor.shutdownNow()
    }

    @Test
    fun smallSharedChargesRefillFromWhenTheyWereMade() {
        val time = PhoneTime()
        // A tenth of the time for an hour, on a limit of a tenth: what is used refills as it goes.
        for (second in 0L until 3_600) time.charge("a", second * 1_000, 100, shared = true)
        assertTrue(time.leftMs("a", 6 * minute, 3_600_000) >= 6 * minute - 2_000, "left ${time.leftMs("a", 6 * minute, 3_600_000)}")
    }

    private fun entry(id: String) = ModelEntry(id, ModelFiles("/$id.pte", "/$id.json"), family = "lfm2.5", contextLength = 4096)

    private fun engine(runtime: FakeRuntime, config: EngineConfig = EngineConfig(), past: List<JobRecord> = emptyList()) =
        Engine(runtime, StaticModelSource(listOf(entry("m"), entry("other"))), laneExecutor.asCoroutineDispatcher(), scope, config, pastRuns = past)
            .also { it.start() }

    private fun ask(client: String, hourlyMs: Long? = null, model: String = "m") = GenerationRequest(
        model,
        PromptInput.Chat(listOf(ChatMessage.text(ChatRole.USER, "from $client"))),
        client = ClientId(client, client, hourlyMs),
    )

    private suspend fun Job.end(): JobEvent {
        for (ignored in stream) Unit
        return outcome.await()
    }

    private fun record(client: String, endedAt: Long, laneMs: Long, queueMs: Long = 0) =
        JobRecord("id", "m", client, endedAt, null, FailureKind.CLIENT_GONE, 0, 0, 0, queueMs, queueMs + laneMs, clientId = client)

    private fun test(block: suspend () -> Unit) = runBlocking { withTimeout(20_000) { block() } }

    @Test
    fun theAllowanceRefillsAndHoldsNoMoreThanAnHoursWorth() {
        val time = PhoneTime()
        val limit = 6 * minute
        assertEquals(limit, time.leftMs("a", limit, 0))
        time.charge("a", 10 * minute, 2 * minute)
        assertEquals(4 * minute, time.leftMs("a", limit, 10 * minute))
        // Six minutes an hour comes back at one minute in ten.
        assertEquals(5 * minute, time.leftMs("a", limit, 20 * minute))
        assertEquals(limit, time.leftMs("a", limit, 500 * minute))
        // A run may take it below zero, and it then waits for that much more.
        time.charge("a", 500 * minute, 7 * minute)
        assertEquals(-minute, time.leftMs("a", limit, 500 * minute))
        val wait = time.waitMs("a", limit, 500 * minute)
        assertTrue(wait in 10 * minute..10 * minute + 100, "$wait")
        assertEquals(0, time.waitMs("a", limit, 500 * minute + wait))
        // Another client, and another limit on the same uses.
        assertEquals(limit, time.leftMs("b", limit, 500 * minute))
        assertEquals(23 * minute, time.leftMs("a", 30 * minute, 500 * minute))
    }

    @Test
    fun aRunCostsItsTimeOnTheLaneHoweverItEndedAndOneThatNeverGotThereCostsNothing() {
        val limit = 5 * minute
        val time =
            PhoneTime(
                listOf(record("gone", 0, laneMs = 3 * minute, queueMs = minute), record("waited", 0, laneMs = 0, queueMs = 2 * minute), record("ping", 0, 40)),
            )
        assertEquals(2 * minute, time.leftMs("gone", limit, 0))
        assertEquals(limit, time.leftMs("waited", limit, 0))
        assertEquals(limit - 1_000, time.leftMs("ping", limit, 0), "a run costs a second at least")
    }

    @Test
    fun aKeyThatRunsOutIsRefusedAndSoIsWhatItHasWaiting() = test {
        val runtime = FakeRuntime().apply { tokenDelayMs = 60 }
        val engine = engine(runtime)
        // A limit of one second an hour: the first run uses all of it.
        val first = engine.submit(ask("greedy", hourlyMs = 1_000))
        val second = engine.submit(ask("greedy", hourlyMs = 1_000))
        val polite = engine.submit(ask("polite"))
        assertTrue(first.end() is JobEvent.Finished, "a run that started finishes")
        val refused = (second.end() as JobEvent.Failed).failure
        assertEquals(FailureKind.OUT_OF_TIME, refused.kind)
        assertTrue(refused.retryAfterMs!! > 0)
        assertTrue(polite.end() is JobEvent.Finished, "another key is not touched")
        val late = assertFailsWith<Refusal.OutOfTime> { engine.submit(ask("greedy", hourlyMs = 1_000)) }
        assertTrue(late.retryAfterMs > 0)
        assertFailsWith<Refusal.OutOfTime> { engine.requireTime(ClientId("greedy", "greedy", 1_000)) }
        // The same key with its limit lifted.
        assertNull(engine.timeLeftMs(ClientId("greedy", "greedy")))
        assertTrue(engine.submit(ask("greedy")).end() is JobEvent.Finished)
        engine.stop(0)
    }

    @Test
    fun theLimitSurvivesARestart() = test {
        val past = listOf(record("greedy", System.currentTimeMillis(), laneMs = 6 * minute))
        val engine = engine(FakeRuntime(), past = past)
        assertFailsWith<Refusal.OutOfTime> { engine.submit(ask("greedy", hourlyMs = 5 * minute)) }
        engine.stop(0)
    }

    @Test
    fun keysTakeTurnsHoweverManyRequestsOneHasWaiting() = test {
        val runtime = FakeRuntime().apply { tokenDelayMs = 60 }
        val engine = engine(runtime)
        val jobs = listOf("a", "a", "a", "b", "b", "c").map { engine.submit(ask(it)) }
        jobs.map { scope.async { it.end() } }.awaitAll()
        val order = runtime.log.filter { it.startsWith("generate") }.map { it.substringAfter("from ").first() }
        assertEquals(listOf('a', 'b', 'c', 'a', 'b', 'a'), order)
        engine.stop(0)
    }

    @Test
    fun theModelInMemoryStillGoesFirstUntilTheNextInTurnHasWaitedLongEnough() = test {
        suspend fun order(affinityMs: Long): List<String> {
            val runtime = FakeRuntime().apply { tokenDelayMs = 60 }
            val engine = engine(runtime, EngineConfig(maxAffinityWaitMs = affinityMs))
            val running = engine.submit(ask("a"))
            engine.status.first { it.running != null }
            // It is b's turn next; its model is not in memory, and a's second request's is.
            val jobs = listOf(running, engine.submit(ask("b", model = "other")), engine.submit(ask("a")))
            jobs.map { scope.async { it.end() } }.awaitAll()
            engine.stop(0)
            return runtime.log.filter { it.startsWith("generate") }.map { it.substringAfter("from ").take(1) }
        }
        assertEquals(listOf("a", "a", "b"), order(affinityMs = 10_000))
        assertEquals(listOf("a", "b", "a"), order(affinityMs = 0))
    }

    @Test
    fun aLimitedKeyGivesWayOnlyWhileAnotherKeyWaits() = test {
        val long = List(40) { "w$it " } + "<|im_end|>"
        suspend fun reply(hourlyMs: Long?, waiting: String?): GenerationResult {
            val runtime = FakeRuntime(reply = { if ("from a" in it) long else listOf("ok", "<|im_end|>") }).apply { tokenDelayMs = 10 }
            val engine = engine(runtime, EngineConfig(giveWayAfterMs = 100))
            val job = engine.submit(ask("a", hourlyMs))
            engine.status.first { it.running != null }
            val other = waiting?.let { engine.submit(ask(it)) }
            val result = (job.end() as JobEvent.Finished).result
            other?.end()
            delay(20)
            engine.stop(0)
            return result
        }
        val gave = reply(hourlyMs = 5 * minute, waiting = "b")
        assertEquals(FinishReason.LENGTH, gave.finishReason)
        assertTrue(gave.completionTokens in 5..30 && gave.content.startsWith("w0 w1"), gave.toString())
        assertEquals(41, reply(hourlyMs = 5 * minute, waiting = null).completionTokens, "nobody waits")
        assertEquals(41, reply(hourlyMs = 5 * minute, waiting = "a").completionTokens, "only its own next request waits")
        assertEquals(41, reply(hourlyMs = null, waiting = "b").completionTokens, "no limit")
    }
}
