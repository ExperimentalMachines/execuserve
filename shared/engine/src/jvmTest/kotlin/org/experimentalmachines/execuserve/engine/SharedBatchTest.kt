package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.cancel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import org.experimentalmachines.execuserve.testing.FakeSharedRuntime
import java.util.concurrent.Semaphore
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class SharedBatchTest : SharedBatchFixture() {
    @Test
    fun everyoneGetsTheirOwnReplyHoweverManyAreServedAtOnce() = test {
        for (stateful in listOf(false, true)) {
            val runtime = runtime(stateful)
            val engine = engine(runtime)
            val replies = (0 until 60).map { of -> async { engine.reply(ask("client ${of % 12}", question(of))).content } }.awaitAll()
            replies.forEachIndexed { of, reply -> assertEquals("Reply to " + question(of).reversed(), reply) }
            val session = runtime.sessions.single()
            assertTrue(session.steps.any { it.size > 10 }, "never more than ${session.steps.maxOf { it.size }} in a step")
            engine.stop(0)
        }
    }

    @Test
    fun aConversationGoesOnFromItsPagesWhateverOthersAskedInBetween() = test {
        for (stateful in listOf(false, true)) {
            val engine = engine(runtime(stateful))
            val first = "Tell me about the history of the city of Manila, please."
            val reply = engine.reply(ask("a", first)).content
            (0 until 9).map { async { engine.reply(ask("other $it", question(it))) } }.awaitAll()
            val next = engine.reply(ask("a", first, reply, "And after that?"))
            assertEquals("Reply to ?taht retfa dnA", next.content)
            // All but the last page of the first turn and what is new.
            assertTrue(next.cachedTokens >= first.length + reply.length - FakeSharedRuntime.PAGE, "only ${next.cachedTokens} of ${next.promptTokens} cached")
            engine.stop(0)
        }
    }

    @Test
    fun aKeyNeverGoesOnFromAnothersPages() = test {
        val engine = engine(runtime())
        val text = "The same long question, asked by two keys that do not know each other."
        assertEquals(0, engine.reply(ask("a", text)).cachedTokens)
        assertEquals(0, engine.reply(ask("b", text)).cachedTokens)
        assertTrue(engine.reply(ask("a", text)).cachedTokens > 0)
        engine.stop(0)
    }

    @Test
    fun aVeryHotPhoneGoesOnAndRefusesNobody() = test {
        env.value = Environment(thermal = ThermalLevel.SEVERE)
        val engine = engine(runtime())
        val replies = (0 until 6).map { of -> async { engine.reply(ask("client $of", question(of))) } }
        replies.awaitAll().forEachIndexed { of, reply -> assertEquals("Reply to " + question(of).reversed(), reply.content) }
        assertEquals(Admission.OPEN, engine.status.value.admission)
        engine.stop(0)
    }

    @Test
    fun aCriticallyHotPhonePausesEveryoneWhereTheyAreAndGoesOn() = test {
        val steps = java.util.concurrent.atomic.AtomicInteger()
        val allAsked = java.util.concurrent.CountDownLatch(1)
        val runtime = runtime(onStep = {
            allAsked.await()
            if (steps.incrementAndGet() == 5) env.value = Environment(thermal = ThermalLevel.CRITICAL)
        })
        val engine = engine(runtime)
        val jobs = (0 until 6).map { of -> engine.submit(ask("client $of", question(of))) }
        allAsked.countDown()
        engine.status.first { it.admission == Admission.PAUSED_THERMAL }
        delay(400)
        assertEquals(5, steps.get(), "it went on though too hot")
        assertFailsWith<Refusal.Paused> { engine.submit(ask("late", "Me too?")) }
        env.value = Environment(thermal = ThermalLevel.SEVERE)
        jobs.forEachIndexed { of, job -> assertEquals("Reply to " + question(of).reversed(), (job.end() as JobEvent.Finished).result.content) }
        engine.stop(0)
    }

    @Test
    fun aPhoneThatStaysTooHotDoesNotKeepThePausedWaitingForEver() = test {
        val engine = engine(runtime(onStep = { env.value = Environment(thermal = ThermalLevel.CRITICAL) }))
        val job = engine.submit(ask("a", question(3)))
        engine.status.first { it.admission == Admission.PAUSED_THERMAL }
        delay(400)
        time.addAndGet(EngineConfig().requestTimeoutMs)
        assertEquals(FailureKind.OVERHEATED, (job.end() as JobEvent.Failed).failure.kind)
        engine.stop(0)
    }

    @Test
    fun aPhoneAboutToSwitchOffEndsThoseThatArePaused() = test {
        val engine = engine(runtime(onStep = { env.value = Environment(thermal = ThermalLevel.CRITICAL) }))
        val job = engine.submit(ask("a", question(3)))
        engine.status.first { it.admission == Admission.PAUSED_THERMAL }
        env.value = Environment(thermal = ThermalLevel.SHUTDOWN)
        assertEquals(FailureKind.OVERHEATED, (job.end() as JobEvent.Failed).failure.kind)
        engine.stop(0)
    }

    @Test
    fun stoppingWhilePausedSaysSoWhateverTheHeatDoes() = test {
        repeat(20) {
            env.value = Environment()
            val allAsked = java.util.concurrent.CountDownLatch(1)
            val engine = engine(
                runtime(onStep = {
                    allAsked.await()
                    env.value = Environment(thermal = ThermalLevel.CRITICAL)
                }),
            )
            val jobs = (0 until 3).map { of -> engine.submit(ask("client $of", question(of))) }
            allAsked.countDown()
            engine.status.first { it.admission == Admission.PAUSED_THERMAL }
            val stopping = async { engine.stop(graceMs = 0) }
            env.value = Environment(thermal = ThermalLevel.SHUTDOWN)
            env.value = Environment(thermal = ThermalLevel.CRITICAL)
            stopping.await()
            jobs.forEach { job ->
                val kind = (job.end() as JobEvent.Failed).failure.kind
                assertTrue(kind == FailureKind.SHUTTING_DOWN || kind == FailureKind.OVERHEATED, "ended as $kind")
            }
            env.value = Environment(thermal = ThermalLevel.SEVERE)
            assertEquals(Admission.STOPPED, engine.status.value.admission)
        }
    }

    @Test
    fun aBurstOfRequestsDoesNotStopThoseBeingWritten() = test {
        val begun = java.util.concurrent.CountDownLatch(1)
        val allAsked = java.util.concurrent.CountDownLatch(1)
        val read = java.util.concurrent.CopyOnWriteArrayList<String>()
        val pauses = ArrayList<Long>()
        var over = 0L
        val engine = engine(
            runtime(
                // Turning a long document into tokens takes a phone some 20 ms and more.
                onEncode = {
                    read += it
                    time.addAndGet(20)
                },
                onStep = {
                    if (over > 0) pauses += time.get() - (20L + 2 * it) - over
                    if (pauses.size == 3) {
                        begun.countDown()
                        allAsked.await()
                    }
                    over = time.get()
                },
            ),
        )
        val writing = async { engine.reply(ask("writer", question(6))) }
        while (!begun.await(1, java.util.concurrent.TimeUnit.MILLISECONDS)) kotlinx.coroutines.yield()
        val many = (0 until 40).map { engine.submit(ask("agent ${it % 2}", question(it))) }
        val one = engine.submit(ask("person", "Only this?"))
        allAsked.countDown()
        writing.await()
        (many + one).forEach { assertIs<JobEvent.Finished>(it.end()) }
        val place = read.indexOfFirst { "Only this?" in it }
        assertTrue(pauses.max() <= 70, "nobody got a word for ${pauses.max()} ms")
        assertTrue(place in 0..6, "the person with one question was taken in ${place + 1}th")
        engine.stop(0)
    }

    @Test
    fun oneThatDoesNotFitLetsSmallerOnesPassButNotForEver() = test {
        val ends = Ends()
        val batch = batch(runtime(), PageBudget(120 * FakeSharedRuntime.PAGE_BYTES), ends)
        batch.ask("writer", long(900))
        repeat(160) { batch.step() }
        // It needs most of the memory for itself, and has a short answer.
        batch.ask("document", long(1_600) + "<|im_end|>\n<|im_start|>user\nWhat is it?")
        val asked = time.get()
        var small = 0
        while ("document" !in ends.owners) {
            // Always enough of them to fill the memory. Their answers are short, so none grows and is pushed out.
            while (batch.sequences.size < 7 && batch.sequences.any { it.owner == "document" }) {
                batch.ask("small ${small++}", long(200 + 70 * (small % 5)) + "<|im_end|>\n<|im_start|>user\nIs it?")
            }
            batch.step()
            // 35.4 s; 46.8 s if small ones may pass it for ever.
            assertTrue(time.get() - asked < 40_000, "the document still waits, after ${ends.owners.size} others")
        }
        assertTrue("small 0" in ends.owners.takeWhile { it != "writer" }, "the short question waited for the document: ${ends.owners.take(5)}")
    }

    @Test
    fun aDocumentIsReadHoweverManyAreWrittenTo() {
        val batch = batch(runtime(picks = 4), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        var writers = 0
        val busy = { while (batch.sequences.count { it.owner != "document" } < 8) batch.ask("writer ${writers++}", long(100 + writers % 9)) }
        busy()
        repeat(4) { batch.step() }
        val document = batch.ask("document", long(3_000) + "<|im_end|>\n<|im_start|>user\nWhat is it?")
        while (document.firstTokenAtMs == 0L) {
            busy()
            batch.step()
            assertTrue(time.get() - document.job.submittedAtMs < 40_000, "${document.unread} still unread")
        }
    }

    @Test
    fun shortQuestionsDoNotWaitForTheDocumentsOfManyClients() {
        val batch = batch(runtime(), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val documents = List(8) { batch.ask("document $it", long(3_000 + it) + "<|im_end|>\n<|im_start|>user\nWhat is it?") }
        val waits = ArrayList<Long>()
        val open = ArrayList<SharedBatch.Sequence>()
        val began = time.get()
        var people = 0
        while (documents.any { it.firstTokenAtMs == 0L }) {
            if (time.get() - began > 2_000L * people) open += batch.ask("person ${people++}", "And why is that so, $people?")
            batch.step()
            open.removeAll { one -> (one.firstTokenAtMs > 0).also { if (it) waits += one.firstTokenAtMs - one.job.submittedAtMs } }
        }
        // 0.5 s; 17.3 s when one document after the other was read to its end first.
        assertTrue(waits.max() < 1_500, "a short question waited ${waits.max()} ms for its first word")
        assertTrue(time.get() - began < 80_000, "the documents took ${time.get() - began} ms")
    }

    @Test
    fun documentsThatWaitToBeReadTakeNoPlaceFromWriters() {
        // Four can be written to at once.
        val batch = batch(runtime(picks = 4), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val documents = List(6) { batch.ask("document $it", long(3_000 + it) + "<|im_end|>\n<|im_start|>user\nWhat is it?") }
        batch.step()
        val question = batch.ask("person", "And why is that so?")
        while (question.firstTokenAtMs == 0L) batch.step()
        val waited = question.firstTokenAtMs - question.job.submittedAtMs
        assertTrue(waited < 1_500, "waited $waited ms for its first word")
        while (!batch.isEmpty) batch.step()
        assertTrue(documents.all { it.firstTokenAtMs > 0 })
    }

    @Test
    fun aCrowdOnASlowPhoneIsWrittenToTogether() {
        // 40 ms a step and 10 ms a token: 16 in 200 ms, 36 in 400.
        val runtime = FakeSharedRuntime(onStep = { time.addAndGet(40L + 10 * it) }, reply = { long(300) })
        val ends = object : Ends() {
            override fun finished(sequence: SharedBatch.Sequence) = Unit
        }
        val batch = batch(runtime, PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), ends)
        repeat(30) { batch.ask("person $it", "Why is that?") }
        while (!batch.isEmpty) batch.step()
        assertEquals(30, runtime.sessions.single().steps.maxOf { it.size }, "written to at once")
    }

    @Test
    fun aKeyWithOneRequestDoesNotWaitForAnothersMany() = test {
        val gate = Semaphore(0)
        val runtime = runtime(onStep = { gate.acquire() })
        val engine = engine(runtime, EngineConfig(maxPerClient = 200, crowdStepMs = 40))
        val order = java.util.concurrent.CopyOnWriteArrayList<String>()
        coroutineScope {
            repeat(40) { of -> async { engine.reply(ask("many", question(of))).also { order += "many" } } }
            engine.status.first { it.queued + it.jobs.size >= 40 || it.jobs.isNotEmpty() }
            val one = async { engine.reply(ask("one", question(1))).also { order += "one" } }
            while (engine.status.value.totals.completed == 0L && one.isActive) {
                gate.release()
                kotlinx.coroutines.delay(1)
            }
            gate.release(100_000)
        }
        assertTrue(order.indexOf("one") < 12, "the single request came ${order.indexOf("one") + 1}th")
        engine.stop(0)
    }

    @Test
    fun withTooLittleMemoryForAllEveryReplyIsStillWhole() = test {
        for (stateful in listOf(false, true)) {
            val runtime = runtime(stateful)
            // The least there is by the engine's own floor is far more than this model needs: set it by hand.
            val session = runtime.open(model.files, ModelFacts(4096), null) as FakeSharedRuntime.Session
            val budget = PageBudget(40 * FakeSharedRuntime.PAGE_BYTES)
            val pool = PagePool(session, budget)
            val done = HashMap<String, String>()
            val batch = SharedBatch(
                session,
                pool,
                budget,
                4096,
                { EngineConfig() },
                { time.get() },
                object : SharedBatch.Listener {
                    override fun started(sequence: SharedBatch.Sequence) = Unit

                    override fun finished(sequence: SharedBatch.Sequence) {
                        sequence.pipeline.finish()
                        done[sequence.job.id] = sequence.pipeline.content.toString()
                    }

                    override fun failed(sequence: SharedBatch.Sequence, kind: FailureKind, message: String) = error("$kind $message")
                },
            )
            repeat(30) { of ->
                val request = ask("client ${of % 5}", question(of))
                val text = "<|im_start|>user\n${question(of)}<|im_end|>\n<|im_start|>assistant\n"
                val prompt = PreparedPrompt(text, chat = true, template = null, toolsOffered = false, startsInThought = false)
                val job = Job("$of", request, model, prompt, time.get(), 4096)
                batch.add(
                    SharedBatch.Sequence(job, text, false, session.encode(text), TokenPipeline(listOf("<|im_end|>"), emptyList(), 4096, false, false), 0f),
                )
            }
            while (!batch.isEmpty) {
                batch.step()
                assertTrue(pool.usedBytes <= budget.bytes)
                assertEquals(pool.usedBytes, session.pages.size * session.pageBytes + session.states.size * session.stateBytes)
            }
            assertEquals(30, done.size)
            done.forEach { (of, reply) -> assertEquals("Reply to " + question(of.toInt()).reversed(), reply) }
            assertTrue(session.steps.sumOf { it.sum() } > (0 until 30).sumOf { session.encode(question(it)).size * 2 }, "nobody had to give way")
            pool.clear()
            assertEquals(0, session.pages.size + session.states.size, "pages or states were never given back")
        }
    }

    @Test
    fun whatIsChargedAddsUpToTheTimeThePhoneWorked() = test {
        val engine = engine(runtime())
        val before = time.get()
        (0 until 20).map { async { engine.reply(ask("client $it", question(it))) } }.awaitAll()
        val worked = time.get() - before
        val charged = engine.status.first { it.recent.size == 20 }.recent.sumOf { it.laneMs }
        assertTrue(charged in worked - 20..worked, "$charged ms charged for $worked ms")
        engine.stop(0)
    }

    @Test
    fun aLongPromptIsReadWhileOthersWriteEvenWhenMemoryIsShort() {
        val runtime = runtime()
        val listener = Ends()
        val ends = listener.owners
        val batch = batch(runtime, PageBudget(60 * FakeSharedRuntime.PAGE_BYTES), listener)
        repeat(6) { batch.ask("writer $it", question(it) + "zy".repeat(30)) }
        repeat(5) { batch.step() }
        batch.ask("reader", "long ".repeat(70))
        var writers = 6
        var steps = 0
        while ("reader" !in ends) {
            batch.step()
            // A stream of others that never ends.
            if (batch.sequences.size < 7) batch.ask("writer ${writers++}", question(writers) + "zy".repeat(30))
            assertTrue(++steps < 3_000, "the reader never got through; ${ends.size} others did")
        }
        val computed = runtime.sessions.single().steps.sumOf { it.sum() }
        val wanted = ends.size * 220
        assertTrue(computed < 3 * wanted, "$computed tokens computed for about $wanted: texts are read over and over")
    }

    @Test
    fun someoneReadingALotDoesNotSlowDownThoseWhoWrite() {
        val batch = batch(runtime(), PageBudget(4_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val writers = List(20) { batch.ask("person $it", "$it " + "some words ".repeat(40)) }
        while (writers.any { it.written == 0 }) batch.step()
        repeat(4) { batch.ask("agent", "$it " + "a long document ".repeat(200)) }
        repeat(20) { batch.step() }
        // By now the agent has had more of the phone than anyone: it gets what fits in the writers' own pace.
        val steps = 50
        val from = time.get()
        repeat(steps) { batch.step() }
        val each = (time.get() - from) / steps
        assertTrue(each <= 200, "a word of a reply every $each ms")
        // It still gets on: the time that writing alone would leave unused.
        assertTrue(each > 150, "$each ms: the agent is not read")
    }

    @Test
    fun aVeryLongDocumentDoesNotHoldUpThoseWhoWriteTheFurtherItIsRead() {
        // A token looks at all that came before it, so each costs more than the last: 1.5 ms at the start, 12 at 14,000.
        var behind = 0
        val runtime =
            FakeSharedRuntime(window = 32_768, onStep = { time.addAndGet((20 + it * 1.5 * (1 + behind / 2_000.0)).toLong()) }, reply = { long(2_000) })
        val batch = batch(
            runtime,
            PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES),
            object : Ends() {
                override fun finished(sequence: SharedBatch.Sequence) = Unit
            },
        )
        val document = batch.ask("agent", long(20_000))
        while (document.read < 14_000) {
            batch.step()
            behind = document.read
        }
        val person = batch.ask("person", "And you?")
        while (!person.writing) batch.step()
        val from = time.get()
        repeat(20) { batch.step() }
        assertTrue(!document.writing, "the document is already read")
        val each = (time.get() - from) / 20
        assertTrue(each < 450, "$each ms for every token of the other's reply")
    }

    @Test
    fun documentsOfManyAreReadOneAfterAnotherAndNotAllAtTheSamePace() {
        val batch = batch(runtime(), PageBudget(4_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val from = time.get()
        val readers = List(6) { batch.ask("person $it", "$it " + "a long document ".repeat(180)) }
        while (readers.any { it.firstTokenAtMs == 0L }) batch.step()
        val waits = readers.map { it.firstTokenAtMs - from }.sorted()
        // In turns of a slice each, everybody would wait for nearly all six.
        assertTrue(waits.first() < waits.last() / 3 && waits.average() < waits.last() * 0.7, "first words after $waits ms")
    }

    @Test
    fun aBeginningThatRequestsSentAtOnceHaveInCommonIsReadOnce() {
        for (stateful in listOf(false, true)) {
            var computed = 0
            val batch = batch(runtime(stateful) { computed += it }, PageBudget(4_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
            val instructions = "what an agent is told before each question ".repeat(60)
            val all = List(8) { batch.ask("agent", instructions + "question $it") }
            while (all.any { it.firstTokenAtMs == 0L }) batch.step()
            assertTrue(computed < instructions.length * 3 / 2, "read $computed tokens for ${instructions.length} in common (state: $stateful)")
        }
    }

    @Test
    fun aShortQuestionDoesNotSitOutTheDocumentOfANewcomer() {
        val listener = Ends()
        val batch = batch(runtime(), PageBudget(2_000 * FakeSharedRuntime.PAGE_BYTES), listener)
        // Two keys chat all the while and take little; another, with eight requests at once, has had much of the phone by now.
        repeat(8) { batch.ask("regular", "$it" + "document ".repeat(60)) }
        while (listener.owners.count { it == "regular" } < 8) {
            // Never both gone at once: a key that finds nobody else starts level with the one that is there.
            mapOf("one" to 50, "two" to 31).forEach { (key, words) -> if (batch.sequences.none { it.owner == key }) batch.ask(key, "word ".repeat(words)) }
            batch.step()
        }
        batch.ask("newcomer", "new ".repeat(750))
        batch.step()
        val question = batch.ask("regular", "short")
        val from = time.get()
        while (question.firstTokenAtMs == 0L) batch.step()
        assertTrue(time.get() - from < 3_000, "waited ${time.get() - from} ms for a first word")
    }

    @Test
    fun whatAKeyHadWhileDocumentsWaitedDoesNotHoldBackItsNextQuestion() {
        val batch = batch(runtime(), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val documents = List(20) { batch.ask("document $it", "$it " + long(3_000 + it)) }
        val open = ArrayList<SharedBatch.Sequence>()
        var longest = 0L
        val until = time.get() + 300_000
        while (documents.any { it.firstTokenAtMs == 0L }) {
            assertTrue(time.get() < until, "documents still unread: ${documents.count { it.firstTokenAtMs == 0L }}")
            // One key with eight short questions at a time, for as long as the last document waits.
            while (batch.sequences.count { it.owner == "busy" } < 8) open += batch.ask("busy", "$asked " + "word ".repeat(20))
            batch.step()
            open.removeAll { one -> (one.firstTokenAtMs > 0).also { if (it) longest = maxOf(longest, one.firstTokenAtMs - one.job.submittedAtMs) } }
            longest = maxOf(longest, open.maxOfOrNull { time.get() - it.job.submittedAtMs } ?: 0)
        }
        // 6 s; 50 s when all of the lead over the waiting documents counted.
        assertTrue(longest < 15_000, "a question waited $longest ms for its first word")
    }

    /** Longer than any of the questions, it is not one of the short ones that are let through; by age alone it waited until all of them were read. */
    @Test
    fun aLongConversationDoesNotWaitForTheManyQuestionsOfOneKey() {
        val batch = batch(runtime(), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        repeat(200) { batch.ask("agent", long(300 + it)) }
        val start = time.get()
        while (time.get() - start < 40_000) batch.step()
        val person = batch.ask("person", long(3_000))
        val asked = time.get()
        while (person.firstTokenAtMs == 0L) batch.step()
        // 19 s; 95 s by age alone.
        assertTrue(person.firstTokenAtMs - asked < 30_000, "waited ${person.firstTokenAtMs - asked} ms")
    }

    /** Its length says nothing about the work: all but the new line is in memory. */
    @Test
    fun aShortLineInALongConversationIsAShortQuestion() {
        val cutOff = object : Ends() {
            override fun finished(sequence: SharedBatch.Sequence) = Unit
        }
        val batch = batch(runtime(), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), cutOff)
        val before = batch.ask("person", long(3_000))
        while (before in batch.sequences) batch.step()
        repeat(12) { batch.ask("other $it", long(2_000 + it)) }
        val start = time.get()
        while (time.get() - start < 1_000) batch.step()
        val next = batch.ask("person", long(3_000) + "<|im_end|>\n<|im_start|>user\nok?")
        val asked = time.get()
        while (next.firstTokenAtMs == 0L) batch.step()
        // 0.5 s; 53 s when it was taken for its whole length.
        assertTrue(next.firstTokenAtMs - asked < 5_000, "waited ${next.firstTokenAtMs - asked} ms")
    }

    /** An app with one key for all its users: each short question that was read put the whole key at the end of the line again. */
    @Test
    fun aLongConversationDoesNotWaitForTheShortQuestionsOfItsOwnKey() {
        val batch = batch(runtime(), PageBudget(20_000 * FakeSharedRuntime.PAGE_BYTES), Ends())
        val person = batch.ask("app", long(3_000))
        val asked = time.get()
        while (person.firstTokenAtMs == 0L && time.get() - asked < 100_000) {
            while (batch.sequences.count { it.owner == "app" && it.firstTokenAtMs == 0L } < 4) batch.ask("app", "?")
            val idle = (1..10).map { "other $it" }.filter { other -> batch.sequences.none { it.owner == other && it.firstTokenAtMs == 0L } }
            idle.forEach { batch.ask(it, long(900) + "<|im_end|>\n<|im_start|>user\nok?") }
            batch.step()
        }
        // 52 s, with ten others who read all the time; 69 s when any prompt of the key that was read counted as its turn.
        assertTrue(time.get() - asked < 60_000, "waited ${time.get() - asked} ms")
    }

    @Test
    fun aRequestHasItsTimeHoweverManyAreServedBesideIt() = test {
        // The watchdog looks four times a second of real time.
        val engine = engine(runtime(onStep = { Thread.sleep(5) }), EngineConfig(requestTimeoutMs = 20_000))
        val from = time.get()
        val ends = List(8) { engine.submit(ask("client $it", "$it " + long(3_000 + it), maxTokens = 20)) }.map { it.end() }
        assertTrue(ends.all { it is JobEvent.Finished }, "${ends.filterNot { it is JobEvent.Finished }}")
        assertTrue(time.get() - from > 40_000, "all were done after ${time.get() - from} ms: nobody waited for long")
    }

    @Test
    fun aRequestThatTakesTooMuchOfThePhoneEnds() = test {
        val engine = engine(runtime(), EngineConfig(requestTimeoutMs = 2_000))
        val end = engine.submit(ask("client", long(3_000))).end()
        assertEquals(FailureKind.DEADLINE, (end as JobEvent.Failed).failure.kind)
    }

    @Test
    fun whoLeavesDoesNotDisturbTheOthers() = test {
        val runtime = runtime(stateful = true)
        val engine = engine(runtime)
        val jobs = (0 until 12).map { engine.submit(ask("client $it", question(it))) }
        jobs.filterIndexed { index, _ -> index % 3 == 0 }.forEach { it.cancel(FailureKind.CLIENT_GONE) }
        jobs.forEachIndexed { index, job ->
            when (val end = job.end()) {
                is JobEvent.Finished -> assertEquals("Reply to " + question(index).reversed(), end.result.content)
                else -> assertEquals(0, index % 3)
            }
        }
        engine.stop(0)
    }

    /** Six ask at once, and the one numbered [ODD] goes wrong. */
    private suspend fun oneGoesWrong(runtime: FakeSharedRuntime, then: suspend (Engine, GenerationRequest) -> Unit = { _, _ -> }) = coroutineScope {
        val engine = engine(runtime)
        val asked = (0 until 6).map { ask("client $it", "A question that fills some pages, number $it") }
        val ends = asked.map { async { engine.submit(it).end() } }.awaitAll()
        ends.forEachIndexed { of, end ->
            if (of == ODD) {
                assertEquals(FailureKind.RUNTIME, assertIs<JobEvent.Failed>(end).failure.kind)
            } else {
                assertEquals("Reply to " + "A question that fills some pages, number $of".reversed(), assertIs<JobEvent.Finished>(end).result.content)
            }
        }
        then(engine, asked[ODD])
        assertEquals(0, engine.status.value.queued)
        engine.stop(0)
    }

    @Test
    fun aTokenWithoutTextEndsItsOwnReplyAlone() = test {
        for (stateful in listOf(false, true)) {
            val runtime = runtime(stateful, reply = { if ("number $ODD" in it) "Reply" + FakeSharedRuntime.NO_TEXT else answer(it) })
            oneGoesWrong(runtime) { engine, again ->
                assertIs<JobEvent.Failed>(engine.submit(again).end())
                engine.reply(ask("client 0", "And now?"))
            }
            assertEquals(1, runtime.sessions.size, "the model was opened again")
        }
    }

    @Test
    fun whatIsNotANumberEndsItsOwnReplyAloneAndIsNotGoneOnFrom() = test {
        for (stateful in listOf(false, true)) {
            val wrong = java.util.concurrent.atomic.AtomicBoolean(true)
            val busy = java.util.concurrent.atomic.AtomicBoolean(true)
            val runtime = runtime(stateful, reply = {
                when {
                    "number $ODD" in it && wrong.get() -> "Reply" + FakeSharedRuntime.NO_NUMBER
                    "Keep" in it -> if (busy.get()) "on ".repeat(1_000) else ""
                    else -> answer(it)
                }
            })
            val engine = engine(runtime)
            val other = engine.submit(ask("other", "Keep writing"))
            val odd = ask("client", "A question that fills some pages, number $ODD")
            assertEquals(FailureKind.RUNTIME, assertIs<JobEvent.Failed>(engine.submit(odd).end()).failure.kind)
            // While the model is still in use the same question finds none of the pages that led there.
            wrong.set(false)
            val again = engine.reply(odd)
            assertEquals(0, again.cachedTokens)
            assertEquals("Reply to " + "A question that fills some pages, number $ODD".reversed(), again.content)
            assertEquals(1, runtime.sessions.size, "the model was opened again beside a reply")
            busy.set(false)
            assertIs<JobEvent.Finished>(other.end())
            // With nobody left it is, in case the fault is in its memory.
            engine.reply(ask("client", "And now?"))
            assertEquals(2, runtime.sessions.size)
            assertTrue(runtime.sessions.first().closed)
            engine.stop(0)
        }
    }

    @Test
    fun aReplyThatCannotBeFinishedFailsAlone() {
        val ends = object : Ends() {
            val failed = ArrayList<String>()

            override fun finished(sequence: SharedBatch.Sequence) {
                // As a tool call of brackets in brackets does to a parser.
                if (sequence.owner == "odd") throw StackOverflowError()
                owners += sequence.owner
            }

            override fun failed(sequence: SharedBatch.Sequence, kind: FailureKind, message: String) {
                assertNotEquals("", message)
                failed += sequence.owner
            }
        }
        // With room for whole replies, and with so little that each ends where its pages do.
        for (pages in listOf(1_000, 4)) {
            ends.failed.clear()
            ends.owners.clear()
            val batch = batch(runtime(), PageBudget(pages * FakeSharedRuntime.PAGE_BYTES), ends)
            for (client in listOf("odd", "a", "b")) batch.ask(client, "The same question, and it is a long one.")
            while (!batch.isEmpty) batch.step()
            assertEquals(listOf("odd"), ends.failed)
            assertEquals(setOf("a", "b"), ends.owners.toSet())
            assertEquals(batch.pool.idleBytes, batch.pool.usedBytes, "pages were left behind")
        }
    }

    @Test
    fun aPromptLongerThanTheModelReadsIsRefusedAndAReplyEndsAtTheWindow() = test {
        val engine = engine(runtime(window = 200))
        val long = assertIs<JobEvent.Failed>(engine.submit(ask("a", "x".repeat(400))).end())
        assertEquals(FailureKind.CONTEXT_OVERFLOW, long.failure.kind)
        val full = engine.reply(ask("a", "abcdefghij".repeat(12)))
        assertEquals(FinishReason.LENGTH, full.finishReason)
        assertEquals(200, full.promptTokens + full.completionTokens)
        engine.stop(0)
    }

    @Test
    fun theTokenLimitCountsTheReplyAlone() = test {
        val engine = engine(runtime())
        val cut = engine.reply(ask("a", question(5), maxTokens = 7))
        assertEquals("Reply t", cut.content)
        assertEquals(FinishReason.LENGTH, cut.finishReason)
        engine.stop(0)
    }

    @Test
    fun paceLearnsWhatAStepCostsAndFollowsAPhoneThatSlowsDown() {
        val pace = Pace()
        repeat(40) { pace.learn(1 + it % 30, 20L + 5 * (1 + it % 30)) }
        assertTrue(pace.tokensIn(200) in 35..36, "20 ms and 5 ms a token: ${pace.tokensIn(200)}")
        repeat(60) { pace.learn(1 + it % 30, 2 * (20L + 5 * (1 + it % 30))) }
        assertTrue(pace.tokensIn(200) in 15..17, "twice as slow: ${pace.tokensIn(200)}")
        val steady = Pace()
        repeat(20) { steady.learn(8, 80) }
        assertTrue(steady.tokensIn(160) in 16..24, "from one size alone: ${steady.tokensIn(160)}")
    }

    @Test
    fun aCharacterSpreadOverTokensComesOutWhole() {
        val utf8 = Utf8()
        val text = "a é 漢 😀!"
        val out = text.encodeToByteArray().map { utf8.add(byteArrayOf(it)) }
        assertEquals(text, out.joinToString(""))
        assertTrue(out.none { '\uFFFD' in it })
        assertContentEquals(listOf("", "", "", "😀"), "😀".encodeToByteArray().map { utf8.add(byteArrayOf(it)) })
    }

    @Test
    fun aPhoneThatIsSlowEvenForOneWritesToManyAtOnce() = test {
        // 250 ms for a step however little is in it: more than a step may take, were it fast.
        val batch = batch(runtime(onStep = { time.addAndGet(230) }), PageBudget(1L shl 30), Ends())
        val first = batch.ask("client", long(400))
        repeat(60) { batch.step() }
        val three = (0 until 3).map { batch.ask("client $it", long(100)) }
        val asked = first.written
        repeat(40) { batch.step() }
        assertTrue(three.all { it.written > 10 } && first.written > asked + 10, "written to each: ${first.written - asked} and ${three.map { it.written }}")
    }

    private companion object {
        /** Which of six goes wrong. */
        const val ODD = 2
    }
}
