package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import org.experimentalmachines.execuserve.testing.FakeRuntime
import org.experimentalmachines.execuserve.testing.FakeSharedRuntime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Several models that serve many, on one lane and in one memory. */
class SharedModelsTest : SharedBatchFixture() {
    private fun sized(vararg ids: String) = ids.map { ModelEntry(it, ModelFiles("/$it.pte", "/m.json"), family = "lfm2.5", sizeBytes = 1_000_000_000) }

    @Test
    fun aRequestForAnotherModelIsNotForgottenWhenNobodyHadBegun() = test {
        val begun = java.util.concurrent.CountDownLatch(1)
        val allAsked = java.util.concurrent.CountDownLatch(1)
        val engine = engine(
            runtime(onStep = {
                if (begun.count > 0) {
                    begun.countDown()
                    allAsked.await()
                    time.addAndGet(11_000)
                }
            }),
        )
        val first = engine.submit(ask("a", "One"))
        while (!begun.await(1, java.util.concurrent.TimeUnit.MILLISECONDS)) kotlinx.coroutines.yield()
        // Two for the model that is loaded, ahead of one for the other, which is then overdue.
        val rest = listOf(ask("a", "Two"), ask("a", "Three"), ask("a", "Four").copy(model = second.id)).map { engine.submit(it) }
        allAsked.countDown()
        (rest + first).forEach { assertIs<JobEvent.Finished>(it.end()) }
        engine.stop(0)
    }

    @Test
    fun usersOfTwoModelsAreServedAtOnceAndOneModelIsKept() = test {
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val engine = engine(runtime, EngineConfig(maxResidentModels = 1))
        val writing = engine.submit(ask("a", long(1_500)))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        repeat(3) { engine.reply(ask("b", "Short $it").copy(model = shared.id)) }
        assertTrue(!writing.outcome.isCompleted, "a user of another model waited for the reply that was being written")
        assertIs<JobEvent.Finished>(writing.end())
        assertEquals(2, runtime.sessions.size, "a model was loaded again")
        time.addAndGet(60_000)
        engine.status.first { it.resident.size == 1 }
        engine.stop(0)
    }

    /** Qwen writes an empty thought before a reply without reasoning and leaves it out of the history, so its replies are only found as they were written. */
    @Test
    fun aReplyThatWasCutOffIsNotReadAgainAtTheNextTurn() = test {
        val qwen = StaticModelSource(listOf(model.copy(family = "qwen3")))
        val engine = Engine(runtime(), qwen, lane, scope, EngineConfig(defaultThinking = false), env, clock = { time.get() }).also { it.start() }
        val question = long(1_000)
        val cut = ask("a", question, maxTokens = 300)
        for (request in listOf(cut, cut.copy(stop = listOf(answer("<|im_start|>user\n$question<|im_end|>").substring(250, 260))))) {
            val first = engine.reply(request)
            assertTrue(first.content.length > 200, "${first.finishReason} ${first.content.length}")
            val next = engine.reply(ask("a", question, first.content, "And then?"))
            assertTrue(next.cachedTokens > question.length + first.content.length, "${first.finishReason}: ${next.cachedTokens} of ${next.promptTokens}")
        }
        engine.stop(0)
    }

    @Test
    fun whatIsRememberedOfAReplyNeverPushesAPromptOutOfTheWindow() = test {
        val qwen = StaticModelSource(listOf(model.copy(family = "qwen3")))
        val engine = Engine(runtime(window = 512), qwen, lane, scope, EngineConfig(defaultThinking = false), env, clock = { time.get() }).also { it.start() }
        val question = long(200)
        val first = engine.reply(ask("a", question, maxTokens = 100))
        // The empty thought the server remembers is longer than what is left of the window.
        val spare = 512 - engine.reply(ask("a", question, first.content, "x", maxTokens = 1)).promptTokens
        val last = engine.reply(ask("a", question, first.content, "x".repeat(spare + 10), maxTokens = 1))
        assertTrue(last.promptTokens < 512)
        engine.stop(0)
    }

    @Test
    fun aLongDocumentDoesNotMakeAnIdlePhoneTurnPeopleAway() = test {
        var document = 400_000L
        val engine = engine(
            runtime(onStep = {
                time.addAndGet(document)
                document = 0
            }),
            EngineConfig(stepDeadlineMs = Long.MAX_VALUE),
        )
        engine.reply(ask("a", "A document"))
        // Eight at once would take eight times as long one by one, but here they are served together.
        List(8) { engine.submit(ask("b", "Short $it")) }.forEach { assertIs<JobEvent.Finished>(it.end()) }
        assertEquals(0, engine.status.value.totals.refused)
        engine.stop(0)
    }

    @Test
    fun aModelIsKnownToShareOnceItWasOpened() = test {
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val engine = engine(runtime)
        engine.reply(ask("b", "First").copy(model = second.id))
        val writing = engine.submit(ask("a", long(1_500)))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        engine.reply(ask("b", "Short").copy(model = second.id))
        assertTrue(!writing.outcome.isCompleted, "it waited for the reply of a model that it could be served beside")
        assertIs<JobEvent.Finished>(writing.end())
        engine.stop(0)
    }

    @Test
    fun usersWhoTakeTurnsWithTwoModelsWaitForNoReload() = test {
        val runtime = runtime()
        val loads = ArrayList<String>()
        val counting = object : LlmRuntime by runtime {
            override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession {
                loads += files.model
                return runtime.open(files, facts, family)
            }
        }
        val engine = Engine(counting, StaticModelSource(listOf(model, shared)), lane, scope, EngineConfig(), env, clock = { time.get() }).also { it.start() }
        repeat(3) {
            engine.reply(ask("a", "One"))
            engine.reply(ask("b", "Two").copy(model = shared.id))
        }
        assertEquals(listOf(model.files.model, shared.files.model), loads)
        engine.stop(0)
    }

    /** A phone with [free] bytes for models and conversations, whatever [EngineConfig.memoryBudgetBytes] says. */
    private inner class ShortPhone(@Volatile var free: Long, private val modelBytes: Long = 0, private val shared: FakeSharedRuntime) : LlmRuntime by shared {
        val open get() = shared.sessions.count { !it.closed }

        override fun spareBytes(): Long = free - shared.sessions.filter { !it.closed }.sumOf { modelBytes + it.pages.size * it.pageBytes }
    }

    @Test
    fun conversationsKeptForLaterMakeWayWhenThePhoneRunsShortOfMemory() = test {
        var least = Long.MAX_VALUE
        lateinit var phone: ShortPhone
        val onStep = { tokens: Int ->
            time.addAndGet(20L + 2 * tokens)
            least = minOf(least, phone.spareBytes())
        }
        phone = ShortPhone(300 * MB, shared = FakeSharedRuntime(bytesOfPage = MB, onStep = onStep, reply = ::answer))
        val config = EngineConfig(memoryBudgetBytes = 1_000_000 * MB)
        val engine = Engine(phone, StaticModelSource(listOf(model)), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        // Each leaves some 27 MB behind.
        repeat(30) { engine.reply(ask("client $it", long(200))) }
        assertTrue(least > -8 * MB, "the phone was short of ${-least / MB} MB")
        engine.stop(0)
    }

    @Test
    fun keptConversationsMakeWayToAnotherAppWhileARequestWaitsForAModel() = test {
        val sized = sized("a-shared", "b-shared")
        val phone = ShortPhone(1_500 * MB, 1_000 * MB, FakeSharedRuntime(bytesOfPage = MB, onStep = { time.addAndGet(20L + 2 * it) }, reply = ::answer))
        val config = EngineConfig(memoryBudgetBytes = 1_000_000 * MB, maxAffinityWaitMs = 1_000_000)
        val engine = Engine(phone, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        repeat(10) { engine.reply(ask("client $it", long(200)).copy(model = sized[0].id)) }
        val writing = engine.submit(ask("a", long(900)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        val waiting = engine.submit(ask("b", "Short").copy(model = sized[1].id))
        phone.free -= 250 * MB
        assertIs<JobEvent.Finished>(writing.end())
        assertTrue(phone.spareBytes() > -8 * MB, "the phone was short of ${-phone.spareBytes() / MB} MB")
        assertIs<JobEvent.Finished>(waiting.end())
        engine.stop(0)
    }

    @Test
    fun aModelForOneConversationTakesNoPlaceFromThoseThatServeMany() = test {
        val many = runtime()
        val one = FakeRuntime()
        val both = object : LlmRuntime by many {
            // As with a thread count of its own: one model of the old kind at a time.
            override val maxResidentModels = 1

            override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession =
                if (files.model == second.files.model) one.open(files, facts, family) else many.open(files, facts, family)
        }
        val engine = Engine(both, StaticModelSource(listOf(model, second)), lane, scope, EngineConfig(), env, clock = { time.get() }).also { it.start() }
        repeat(2) {
            engine.reply(ask("a", "One"))
            engine.reply(ask("b", "Two").copy(model = second.id))
        }
        assertEquals(1 to 1, many.sessions.size to one.sessions.size)
        engine.stop(0)
    }

    @Test
    fun aSecondModelForOneConversationTakesThePlaceOfTheFirst() = test {
        val third = second.copy(id = "third", files = ModelFiles("/third.pte", "/third.json"))
        val many = runtime()
        val one = FakeRuntime()
        val both = object : LlmRuntime by many {
            override val maxResidentModels = 1

            override fun open(files: ModelFiles, facts: ModelFacts, family: String?): ModelSession =
                (if (files.model == model.files.model) many else one).open(files, facts, family)
        }
        val engine = Engine(both, StaticModelSource(listOf(model, second, third)), lane, scope, EngineConfig(), env, clock = { time.get() }).also { it.start() }
        for (id in listOf(model.id, second.id, third.id, model.id)) {
            engine.reply(ask("a", "One").copy(model = id))
            time.addAndGet(1_000)
        }
        assertEquals(1 to 2, many.sessions.size to one.sessions.size)
        engine.stop(0)
    }

    @Test
    fun aModelNobodyUsesMakesWayToAnotherAppDuringALongReply() = test {
        val sized = sized("a-shared", "b-shared")
        val shared = FakeSharedRuntime(bytesOfPage = MB, onStep = { time.addAndGet(20L + 2 * it) }, reply = ::answer)
        val phone = ShortPhone(3_000 * MB, sized[0].sizeBytes, shared)
        val config = EngineConfig(memoryBudgetBytes = 1_000_000 * MB)
        val engine = Engine(phone, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        engine.reply(ask("b", "Short").copy(model = sized[1].id))
        val writing = engine.submit(ask("a", long(900)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        assertEquals(2, phone.open)
        phone.free -= 1_500 * MB
        assertIs<JobEvent.Finished>(writing.end())
        assertEquals(1, phone.open)
        engine.stop(0)
    }

    @Test
    fun whatIsKeptMakesWayToAnotherAppWhileNobodyAsks() = test {
        val sized = sized("a-shared", "b-shared")
        val shared = FakeSharedRuntime(bytesOfPage = MB, onStep = { time.addAndGet(20L + 2 * it) }, reply = ::answer)
        val phone = ShortPhone(3_000 * MB, sized[0].sizeBytes, shared)
        val config = EngineConfig(memoryBudgetBytes = 1_000_000 * MB)
        val engine = Engine(phone, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        // Some 27 MB each, and more in all than is always left to conversations.
        repeat(12) { engine.reply(ask("client $it", long(200)).copy(model = sized[minOf(it, 1)].id)) }
        phone.free = sized[0].sizeBytes + ModelMemory.LEAST_PAGES
        time.addAndGet(60_000)
        withTimeoutOrNull(5_000) { while (phone.spareBytes() < 0) delay(5) }
        assertTrue(phone.spareBytes() >= 0, "the phone was short of ${-phone.spareBytes() / MB} MB")
        assertEquals(1, phone.open)
        engine.stop(0)
    }

    @Test
    fun aModelNobodyUsesMakesWayWhenThePhoneHasNoRoomForTwo() = test {
        val sized = sized("a-shared", "b-shared")
        val phone = ShortPhone(2_000 * MB, sized[0].sizeBytes, runtime())
        val config = EngineConfig(memoryBudgetBytes = 1_000_000 * MB)
        val engine = Engine(phone, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        engine.reply(ask("a", "One").copy(model = sized[0].id))
        engine.reply(ask("a", "Two").copy(model = sized[1].id))
        assertEquals(1, phone.open)
        engine.stop(0)
    }

    @Test
    fun theMemoryKeptForConversationsIsCountedOnceForAllModels() = test {
        val sized = sized("a-shared", "b-shared")
        val models = 2 * (sized[0].sizeBytes + ModelMemory.RUNTIME_BYTES)
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val config = EngineConfig(memoryBudgetBytes = models + ModelMemory.LEAST_PAGES * 3 / 2)
        val engine = Engine(runtime, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        val first = engine.submit(ask("a", long(600)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == first.id }
        engine.reply(ask("b", "Short").copy(model = sized[1].id))
        assertTrue(!first.outcome.isCompleted, "it waited for a reply though both models fit")
        assertIs<JobEvent.Finished>(first.end())
        engine.stop(0)
    }

    @Test
    fun aThirdModelWaitsForAsManyAsAreInItsWay() = test {
        val sized = sized("a-shared", "b-shared", "c-shared")
        val need = ModelMemory.needFor(sized[0])!!
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val config = EngineConfig(memoryBudgetBytes = 2 * need + need / 2)
        val engine = Engine(runtime, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        val first = engine.submit(ask("a", long(600)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == first.id }
        val second = engine.submit(ask("b", long(1_500)).copy(model = sized[1].id))
        engine.status.first { status -> status.jobs.any { it.id == second.id } }
        val third = engine.submit(ask("c", "Short").copy(model = sized[2].id))
        time.addAndGet(11_000)
        engine.reply(ask("d", "Me too").copy(model = sized[1].id))
        assertTrue(!third.outcome.isCompleted, "a request for the model that stays waited for the one that comes")
        assertIs<JobEvent.Finished>(third.end())
        assertTrue(first.outcome.isCompleted && !second.outcome.isCompleted, "it waited for more than was in its way")
        assertIs<JobEvent.Finished>(second.end())
        engine.stop(0)
    }

    @Test
    fun aModelThatDoesNotFitBesideTheBusyOneWaits() = test {
        val sized = sized("a-shared", "b-shared")
        val need = ModelMemory.needFor(sized[0])!!
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val config = EngineConfig(memoryBudgetBytes = need + need / 2)
        val engine = Engine(runtime, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        val writing = engine.submit(ask("a", long(600)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        engine.reply(ask("b", "Short").copy(model = sized[1].id))
        assertTrue(writing.outcome.isCompleted, "two models that do not fit together were in memory at once")
        assertIs<JobEvent.Finished>(writing.end())
        engine.stop(0)
    }

    @Test
    fun aSecondModelIsNotLoadedIntoTheMemoryOfConversations() = test {
        val sized = sized("a-shared", "b-shared")
        // Both fit, with 50 pages: the conversation has more than 90 when the other is asked for.
        val config = EngineConfig(memoryBudgetBytes = 2 * ModelMemory.needFor(sized[0])!! - ModelMemory.LEAST_PAGES + 50 * FakeSharedRuntime.PAGE_BYTES)
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val engine = Engine(runtime, StaticModelSource(sized), lane, scope, config, env, clock = { time.get() }).also { it.start() }
        val writing = engine.submit(ask("a", long(1_500)).copy(model = sized[0].id))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        engine.reply(ask("b", "Short").copy(model = sized[1].id))
        assertTrue(writing.outcome.isCompleted, "the second model was loaded beside a conversation that left no room for it")
        engine.stop(0)
    }

    @Test
    fun unloadingABusyModelWaitsForItsOwnRepliesOnly() = test {
        val engine = engine(runtime(onStep = { Thread.sleep(1) }))
        val other = engine.submit(ask("a", long(1_500)))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == other.id }
        val own = engine.submit(ask("b", long(300)).copy(model = shared.id))
        engine.status.first { status -> status.jobs.any { it.id == own.id } }
        val unloading = async { engine.unload(shared.id) }
        engine.reply(ask("c", "Me too"))
        assertTrue(!own.outcome.isCompleted, "a request for the other model waited for the unload")
        unloading.await()
        assertTrue(own.outcome.isCompleted && !other.outcome.isCompleted, "the unload waited for the wrong replies")
        assertIs<JobEvent.Finished>(own.end())
        assertIs<JobEvent.Finished>(other.end())
        engine.stop(0)
    }

    @Test
    fun theModelStaysWhenTheLastClientLeaves() = test {
        val runtime = runtime(onStep = { Thread.sleep(1) })
        val engine = engine(runtime)
        val leaving = engine.submit(ask("a", long(1_500)))
        engine.status.first { it.lane == LaneState.GENERATING }
        leaving.cancel(FailureKind.CANCELLED)
        leaving.end()
        engine.reply(ask("b", "Short"))
        assertEquals(1, runtime.sessions.size, "the model was loaded again")
        engine.stop(0)
    }

    @Test
    fun aLateDocumentBehindAReplyGetsTheMemoryOfALaterRequestOfAnotherModel() {
        val runtime = runtime()
        // The reply needs 88 pages in the end and the later one 163: no room for the document's 66 while both go on.
        val budget = PageBudget(255 * FakeSharedRuntime.PAGE_BYTES)
        val batches = ArrayList<SharedBatch>()
        val ends = List(2) { which ->
            object : Ends() {
                override fun needsMemory(job: Job): Boolean = batches[1 - which].giveWayTo(job)
            }
        }
        ends.forEach { batches += batch(runtime, budget, it) }
        val reply = batches[0].ask("writer", long(700))
        while (reply.firstTokenAtMs == 0L) batches[0].step()
        time.addAndGet(2)
        val later = batches[1].ask("later", long(1_300))
        while (budget.availableBytes >= 60 * FakeSharedRuntime.PAGE_BYTES) batches.forEach { it.step() }
        val document = batches[0].ask("document", long(1_000) + "<|im_end|>\n<|im_start|>user\nIs it?", sentAt = later.job.submittedAtMs - 1)
        while (batches.any { !it.isEmpty }) batches.filter { !it.isEmpty }.forEach { it.step() }
        assertTrue(document.firstTokenAtMs > 0)
        assertEquals(listOf("document", "writer"), ends[0].owners)
        assertEquals(listOf("later"), ends[1].owners)
    }

    @Test
    fun unloadingAnIdleModelHoldsUpNobody() = test {
        val engine = engine(runtime(onStep = { Thread.sleep(1) }), EngineConfig(maxResidentModels = 2))
        engine.reply(ask("b", "Short").copy(model = second.id))
        val writing = engine.submit(ask("a", long(1_500)))
        engine.status.first { it.lane == LaneState.GENERATING && it.running?.id == writing.id }
        val unloading = async { engine.unload(second.id) }
        engine.reply(ask("c", "Me too"))
        unloading.await()
        assertTrue(!writing.outcome.isCompleted, "the unload or a new request waited for the reply that was being written")
        assertEquals(listOf(model.id), engine.status.value.resident.map { it.id })
        assertIs<JobEvent.Finished>(writing.end())
        engine.stop(0)
    }

    @Test
    fun aDocumentIsNotLeftWaitingForTheMemoryOfAnotherModel() {
        val runtime = runtime()
        val budget = PageBudget(120 * FakeSharedRuntime.PAGE_BYTES)
        val batches = ArrayList<SharedBatch>()
        val ends = List(2) { which ->
            object : Ends() {
                override fun needsMemory(job: Job): Boolean = batches[1 - which].giveWayTo(job)
            }
        }
        ends.forEach { batches += batch(runtime, budget, it) }
        val short = "<|im_end|>\n<|im_start|>user\nIs it?"
        var small = 0
        val busy = { while (batches[1].sequences.size < 6) batches[1].ask("small ${small++}", long(200 + 70 * (small % 5)) + short) }
        busy()
        repeat(5) { batches[1].step() }
        val asked = time.get()
        time.addAndGet(1)
        batches[0].ask("document", long(1_600) + short)
        while (ends[0].owners.isEmpty()) {
            busy()
            batches.forEach { it.step() }
            assertTrue(time.get() - asked < 30_000, "the document still waits, after ${ends[1].owners.size} others")
        }
    }

    @Test
    fun twoModelsShortOfMemoryBothGetThrough() {
        val runtime = runtime(stateful = true)
        val budget = PageBudget(30 * FakeSharedRuntime.PAGE_BYTES)
        val batches = ArrayList<SharedBatch>()
        val ends = List(2) { which ->
            object : Ends() {
                override fun needsMemory(job: Job): Boolean = batches[1 - which].giveWayTo(job)
            }
        }
        ends.forEach { batches += batch(runtime, budget, it) }
        // All in the same millisecond: something else has to say who goes first.
        repeat(6) { batches[it % 2].ask("client $it", "$it " + "word ".repeat(25)) }
        var steps = 0
        while (batches.any { !it.isEmpty }) {
            batches.filter { !it.isEmpty }.forEach { it.step() }
            assertTrue(++steps < 5_000, "stuck after ${ends.sumOf { it.owners.size }} of 6")
        }
        assertEquals(6, ends.sumOf { it.owners.size })
    }

    @Test
    fun modelsShareTheMemoryForConversationsAndTheUnusedPagesGoFirst() {
        val budget = PageBudget(10 * FakeSharedRuntime.PAGE_BYTES)
        val runtime = runtime()
        val (one, two) = List(2) { PagePool(runtime.open(model.files, ModelFacts(4096), null) as FakeSharedRuntime.Session, budget) }
        val held = List(8) { checkNotNull(one.page()) }
        var parent = one.root("a")
        held.forEachIndexed { index, block -> parent = one.learn(block, parent, IntArray(FakeSharedRuntime.PAGE) { index }).id }
        one.release(held)
        assertEquals(8, one.knownPages)
        val other = List(10) { two.page() }
        assertTrue(other.all { it != null })
        assertEquals(0, one.knownPages)
        assertEquals(null, two.page())
        assertEquals(budget.bytes, budget.usedBytes)
    }

    private companion object {
        const val MB = 1024L * 1024
    }

    @Test
    fun theRepliesOfManyUsersAndOfOneWithManyConversationsAreRemembered() = test {
        // Qwen3's template never writes the empty think block back into the history: only what the engine remembers makes a later turn a hit.
        val qwen = model.copy(family = "qwen3")
        for (client in listOf({ i: Int -> "client $i" }, { _: Int -> "one key for all" })) {
            val config = EngineConfig(defaultThinking = false)
            val engine = Engine(runtime(), StaticModelSource(listOf(qwen)), lane, scope, config, env, clock = { time.get() }).also { it.start() }
            val first = (0 until 40).map { engine.reply(ask(client(it), "$it " + long(100))) }
            for ((i, reply) in first.withIndex()) {
                val next = engine.reply(ask(client(i), "$i " + long(100), reply.content, "And then?"))
                assertTrue(next.cachedTokens > reply.promptTokens, "conversation $i read its first reply again")
            }
            engine.stop(0)
        }
    }

    @Test
    fun aBusyClientDoesNotPushAnothersRequestsOutOfTheLog() = test {
        val engine = engine(runtime())
        engine.reply(ask("quiet", "One"))
        repeat(60) { engine.reply(ask("busy", "Question $it")) }
        assertTrue(engine.status.value.recent.any { it.clientId == "quiet" })
        engine.stop(0)
    }
}
