package org.experimentalmachines.execuserve.engine

import kotlin.random.Random

/**
 * The conversations one [SharedSession] is serving, and what each step computes.
 *
 * Every step is one forward pass for as many of them as the phone can carry: one token for each
 * reply being written, and with the room left, the next part of a prompt. Requests join and
 * leave between steps, as in vLLM and llama.cpp's server. What differs is who decides the size
 * of a step: not a fixed number of slots, but [Pace], which learns what a step costs on this
 * phone as warm as it is now, and [EngineConfig.crowdStepMs], how long everyone may wait for
 * the next word. A phone that slows down carries fewer at once.
 *
 * Fairness is between API keys, not requests: places go round the keys ([ranked]), and prompts
 * are read for the key that has had the least of the phone so far, the virtual token counter of
 * "Fairness in Serving Large Language Models" (Sheng et al., 2024) with time in place of tokens.
 *
 * When memory runs out, the conversation last in line gives up its pages and reads its text
 * again later, once all of it fits; nothing that was written is lost.
 *
 * Not thread-safe; used only on the compute lane.
 */
internal class SharedBatch(
    val session: SharedSession,
    val pool: PagePool,
    private val budget: PageBudget,
    val window: Int?,
    private val config: () -> EngineConfig,
    private val clock: () -> Long,
    private val listener: Listener,
) {
    /** What the engine does when a conversation gets its first place, and when it ends. */
    interface Listener {
        /** Whether [job] may start now, beside [started] others of its key: a key with a limit must not overspend it many at a time. */
        fun mayStart(job: Job, started: Int): Boolean = true

        /** [job] had [ms] more of the phone's time. */
        fun spent(job: Job, ms: Double) = Unit

        /** Conversations of other models hold the memory [job] needs to go on: whether one of them let go of some. */
        fun needsMemory(job: Job): Boolean = false

        fun started(sequence: Sequence)

        fun finished(sequence: Sequence)

        fun failed(sequence: Sequence, kind: FailureKind, message: String)
    }

    /** One request: its tokens, the pages that hold those read so far, and its reply. */
    class Sequence(val job: Job, val text: String, val verbatim: Boolean, prompt: IntArray, val pipeline: TokenPipeline, val temperature: Float) {
        val owner: String get() = job.request.client.id
        val promptTokens = prompt.size
        val written: Int get() = tokens.size - promptTokens

        /** Prompt tokens that did not have to be read, and the reply's share of the phone's time. */
        var reused = 0
            internal set
        var phoneMs = 0.0
            internal set
        var startedAtMs = 0L
            internal set
        var firstTokenAtMs = 0L
            internal set

        /** The window or the memory was full before the reply ended by itself. */
        var full = false
            internal set

        internal val tokens = Tokens(prompt)
        internal val blocks = ArrayList<PagePool.Block>()

        /** How many of [blocks] can be found by others. */
        internal var known = 0
        internal var read = 0
        internal var state = PagePool.NONE

        /** The newest page of the reply, whose kept state the next one replaces. */
        internal var newest: PagePool.Block? = null

        /** Since when it has had a place, or zero, and since when it waits for one. */
        internal var placeSince = 0L
        internal var waitingSince = job.submittedAtMs

        /** Whether it gave up its pages once: what it reads again was not cached, and is no gain. */
        internal var dropped = false
        internal val random = Random(job.id.hashCode())
        internal val pending = Utf8()

        /** The length of the first [count] tokens of the prompt, as if all were as long: the engine counts tokens. */
        internal fun charsIn(count: Int): Int = (text.length.toLong() * count / promptTokens).toInt()

        internal val unread: Int get() = tokens.size - read
        internal val writing: Boolean get() = unread == 1 && written > 0
    }

    private class Part(val sequence: Sequence, val run: StepRun)

    private val all = ArrayList<Sequence>()
    private val served = HashMap<String, Double>()

    /** Since when each key waits for the first of its prompts to be read to its end, and which those are. */
    private val unreadSince = HashMap<String, Long>()
    private var firsts = emptySet<Sequence>()

    /** What each still has to read, looked up once a step. */
    private val left = HashMap<Sequence, Int>()
    val pace = Pace()

    /** Something the model computed was not a number. The fault may be in its memory, so it is opened again for the next request that finds nobody served. */
    var suspect = false
        private set

    val isEmpty: Boolean get() = all.isEmpty()
    val sequences: List<Sequence> get() = all

    fun add(sequence: Sequence) {
        // A key that was away has not saved up a claim. One that had more than the others owes them
        // a little, and not all of it: who chats all day must not wait out a newcomer's document.
        if (all.none { it.owner == sequence.owner }) {
            val least = all.minOfOrNull { served.getValue(it.owner) } ?: 0.0
            served[sequence.owner] = (served[sequence.owner] ?: least).coerceIn(least, least + MOST_OWED_MS)
        }
        all += sequence
    }

    /** Takes back the requests that have had no place yet, all, those of [owner] or those that came [after] another: its model's turn has come, or their key's time is used up. */
    fun withdraw(owner: String? = null, after: Job? = null): List<Sequence> =
        all.filter { it.startedAtMs == 0L && owner in setOf(null, it.owner) && (after == null || ORDER.compare(it.job, after) > 0) }.also { all.removeAll(it) }

    /**
     * Goes on with the request of [owner] that began first and ends the others it has begun, for its key's time is used up:
     * a reply where it is, and one that has no word yet with [message].
     */
    fun keepOne(owner: String, message: String) =
        all.filter { it.startedAtMs > 0 && it.owner == owner && it.job.cancelled == null }.sortedBy { it.startedAtMs }.drop(1).forEach {
            if (it.written > 0) {
                it.pipeline.cutHere()
                finish(it)
            } else {
                fail(it, FailureKind.OUT_OF_TIME, message)
            }
        }

    /** Fails everything, after a step that left the model in an unknown state or when it is closed. One that was already told to end keeps that reason. */
    fun abandon(message: String) = all.toList().forEach { one ->
        one.job.cancelled?.let { fail(one, it, "") } ?: fail(one, FailureKind.RUNTIME, message)
    }

    /** One forward pass, and what came of it. */
    fun step() {
        clean(clock())
        if (all.isEmpty()) return forget()
        left.clear()
        val order = ranked(clock())
        val places = places(order)
        val parts = plan(order, places)
        // It pushed out everyone behind it, and that was not enough.
        stuck?.takeIf { !othersHold }?.let {
            if (it.written > 0) finish(it.apply { full = true }) else fail(it, FailureKind.CONTEXT_OVERFLOW, TOO_LARGE)
        }
        if (parts.isEmpty()) return
        val began = clock()
        val chosen = try {
            session.step(parts.map { it.run })
        } finally {
            charge(parts, clock() - began)
        }
        var next = 0
        for (part in parts) {
            // Not for one that was let through because it is short, or a key's short ones would keep its long one waiting.
            if (part.run.pick != null && part.sequence in firsts) unreadSince.remove(part.sequence.owner)
            settle(part)
            if (part.run.pick == null) continue
            val token = chosen[next++]
            if (token == SharedSession.NOT_A_NUMBER) spoiled(part.sequence) else alone(part.sequence) { accept(part.sequence, token) }
        }
        if (all.isEmpty()) forget()
    }

    /** What goes wrong with the text of one reply ends that reply and no other: the step it came from was sound. */
    private inline fun alone(sequence: Sequence, work: () -> Unit) = try {
        work()
    } catch (failure: Throwable) {
        fail(sequence, FailureKind.RUNTIME, failure.message ?: failure::class.simpleName ?: "error")
    }

    /** Ends a reply whose next token is not a number, and sees to it that nobody goes on from its pages. */
    private fun spoiled(sequence: Sequence) {
        suspect = true
        pool.forget(sequence.blocks)
        fail(sequence, FailureKind.RUNTIME, "The model computed something that is not a number.")
    }

    /**
     * How many tokens of [sequence] have to be computed before its next one. Not those of a
     * conversation that is still in memory: taken for its full length, a short new line in a long
     * chat waited behind everyone, until its pages had been given away and it was as long as that.
     */
    private fun left(sequence: Sequence): Int =
        left.getOrPut(sequence) { sequence.unread - if (sequence.read == 0) pool.known(pool.root(sequence.owner), sequence.tokens) else 0 }

    private fun forget() {
        left.clear()
        served.clear()
        unreadSince.clear()
        firsts = emptySet()
    }

    private fun charge(parts: List<Part>, took: Long) {
        pace.learn(parts.sumOf { it.run.tokens.size }, took)
        val work = parts.sumOf { it.weight }
        for (part in parts) {
            val share = took * part.weight / work
            part.sequence.phoneMs += share
            served[part.sequence.owner] = served.getValue(part.sequence.owner) + share
            listener.spent(part.sequence.job, share)
        }
    }

    /**
     * Lets go of the pages of one request that came after [job], for that one of another model.
     * Only of a later one: of two models that wait for each other's memory, one then always goes on.
     */
    fun giveWayTo(job: Job): Boolean {
        val last = all.filter { it.holds }.maxWithOrNull(compareBy(ORDER) { it.job })?.takeIf { ORDER.compare(it.job, job) > 0 } ?: return false
        drop(last)
        last.placeSince = 0
        return true
    }

    /** Ends the requests that were cancelled, had all the time they may take, cannot fit or waited too long. */
    fun clean(now: Long = clock()) {
        val patience = config().queueTimeoutMs
        for (sequence in all.toList()) {
            val job = sequence.job
            val waited = now - job.submittedAtMs
            when {
                job.cancelled != null -> fail(sequence, job.cancelled!!, "")
                sequence.phoneMs >= config().requestTimeoutMs -> fail(sequence, FailureKind.DEADLINE, "")
                sequence.startedAtMs == 0L && pagesFor(sequence) * session.pageBytes + 2 * session.stateBytes > budget.bytes ->
                    fail(sequence, FailureKind.CONTEXT_OVERFLOW, TOO_LARGE)
                sequence.startedAtMs == 0L && waited >= patience ->
                    fail(sequence, FailureKind.QUEUE_TIMEOUT, "Waited ${waited / Units.MS_PER_SECOND} s for the model without reaching it.")
            }
        }
    }

    /**
     * Everyone, first in line first. Every key's first request comes before any key's second, so
     * a key with many gets the places others leave. Within that, who has a place keeps it, the
     * longest served first, until it has had it for [EngineConfig.giveWayAfterMs] while others
     * wait; then the key that has had the least of the phone, then who came first.
     */
    private fun ranked(now: Long): List<Sequence> {
        val started = all.filter { it.startedAtMs > 0 }.groupingBy { it.owner }.eachCount().toMutableMap()
        val ready = all.filter {
            if (it.startedAtMs > 0) return@filter true
            val beside = started[it.owner] ?: 0
            listener.mayStart(it.job, beside).also { may -> if (may) started[it.owner] = beside + 1 }
        }
        val turn = config().giveWayAfterMs
        if (ready.any { it.placeSince == 0L }) ready.filter { it.placeSince > 0 && now - it.placeSince >= turn }.forEach { rest(it, now) }
        val own = compareBy<Sequence>({ it.placeSince == 0L }, { it.waitingSince })
        return ready.groupBy { it.owner }.values
            .flatMap { mine -> mine.sortedWith(own).mapIndexed { place, sequence -> place to sequence } }
            .sortedWith(
                compareBy(
                    { it.first },
                    { it.second.placeSince == 0L },
                    { it.second.placeSince },
                    { if (it.second.placeSince == 0L) served.getValue(it.second.owner) else 0.0 },
                    { it.second.waitingSince },
                ),
            )
            .map { it.second }
    }

    private fun rest(sequence: Sequence, now: Long) {
        if (sequence.placeSince > 0) sequence.waitingSince = now
        sequence.placeSince = 0
    }

    /**
     * Who takes part: as many as can each have a token in time, and of those that hold nothing
     * yet only while their whole text fits. One that does not fit lets those behind it pass for
     * [EngineConfig.maxAffinityWaitMs]; then it holds them back, or a long prompt would wait for
     * as long as short ones keep coming.
     */
    private fun places(order: List<Sequence>): List<Sequence> {
        val now = clock()
        // However many are written to, a step has room for one that is read.
        val most = minOf(session.maxStepPicks - 1, session.maxStepTokens - LEAST_READ).coerceAtLeast(1)
        val count = pace.tokensIn(atLeastTwice(config().crowdStepMs)).coerceIn(1, most)
        val placed = ArrayList<Sequence>()
        var writing = 0
        var blocked = false
        order.forEachIndexed { at, sequence ->
            if (writing >= count) return@forEachIndexed rest(sequence, now)
            val late = now - sequence.waitingSince >= config().maxAffinityWaitMs
            val enters = sequence.holds ||
                (at == 0 && !othersHold) ||
                (!blocked && (fits(sequence, order, at, placed.size) || (late && othersMakeRoom(sequence, order, at, placed.size))))
            if (!enters && late) blocked = true
            if (!enters) return@forEachIndexed rest(sequence, now)
            placed += sequence
            // One that still has much to read is not written to for a while, and takes nobody's place there.
            if (pace.msFor(left(sequence)) <= atLeastTwice(config().readStepMs)) writing++
            begin(sequence, now)
        }
        return placed
    }

    /**
     * [stepMs], or twice what a step takes with a single token in it, if that is more. On a phone
     * that needs longer than [stepMs] for one person, the others would wait until that reply is
     * done, though most of a step's time there does not depend on how many are written to.
     */
    private fun atLeastTwice(stepMs: Long): Long = maxOf(stepMs, (2 * pace.msFor(1)).toLong())

    private fun begin(sequence: Sequence, now: Long) {
        if (sequence.placeSince == 0L) sequence.placeSince = now
        if (sequence.startedAtMs > 0) return
        sequence.startedAtMs = now
        listener.started(sequence)
    }

    /**
     * Whether all of [sequence]'s text fits, with those behind it out of the way and [before] it
     * going on for a while. One that began regardless would push others out and be pushed out in
     * turn, and the phone would read the same texts over and over.
     */
    private fun fits(sequence: Sequence, order: List<Sequence>, at: Int, before: Int): Boolean {
        val need = pagesFor(sequence) - pool.known(pool.root(sequence.owner), sequence.tokens) / session.pageTokens + before * GROWTH_PAGES
        val behind = order.drop(at + 1).sumOf { it.blocks.count { block -> block.users == 1 } }
        return need * session.pageBytes + 2 * session.stateBytes <= budget.availableBytes + behind * session.pageBytes
    }

    /** Takes the memory of later requests of other models until [sequence] fits. */
    private fun othersMakeRoom(sequence: Sequence, order: List<Sequence>, at: Int, before: Int): Boolean {
        while (!fits(sequence, order, at, before)) if (!listener.needsMemory(sequence.job)) return false
        return true
    }

    private fun pagesFor(sequence: Sequence): Int = sequence.tokens.size / session.pageTokens + 1

    /** Whether conversations of other models that are going on hold memory. */
    private val othersHold: Boolean get() = budget.pools.any { it !== pool && it.usedBytes > it.idleBytes }

    private val Sequence.holds: Boolean get() = blocks.isNotEmpty() || state >= 0

    /** The first in line, when it found no memory for its next token. */
    private var stuck: Sequence? = null

    private fun plan(order: List<Sequence>, places: List<Sequence>): List<Part> {
        val writers = places.filter { it.writing }
        val cost = readingCost()
        val (first, later) = readers(places, cost)
        val readers = first + later
        // Beside writers it is longer for a key that had no more of the phone than they; one that
        // reads and reads gets what their own pace leaves.
        val limitMs = when {
            writers.isEmpty() -> READ_ALONE_MS
            readers.any { mayDelay(it, writers) } -> config().readStepMs
            else -> config().writeStepMs
        }
        val room = if (readers.isEmpty()) writers.size else minOf(maxOf(pace.tokensIn(atLeastTwice(limitMs)), writers.size + LEAST_READ), session.maxStepTokens)
        val plan = Plan(order, room)
        writers.forEach { plan.add(it) }
        // One that takes less than what is left of the first in line does not wait for it: such ones have up to half of what is read.
        var half = (room - writers.size) / 2
        for (one in (first.sortedBy(cost) + later.sortedBy(cost)).filter { cost(it) < cost(readers.first()) }) {
            // The last row of a step is for the first in line.
            if (plan.parts.size < session.maxStepPicks - 1) half -= plan.add(one, half)
        }
        readers.forEach { plan.add(it) }
        stuck = order.firstOrNull()?.takeIf { it in plan.starved }
        return plan.parts
    }

    /**
     * Those of [places] that are read: the first of every key, then what else the keys have. The
     * firsts go by how long their key has waited since its last first was read to the end.
     * By the time each was sent, whoever came after a key with a hundred questions or a pile of
     * documents would wait until all of those were read.
     */
    private fun readers(places: List<Sequence>, cost: (Sequence) -> Double): Pair<List<Sequence>, List<Sequence>> {
        val now = clock()
        unreadSince.keys.retainAll(all.filter { !it.writing }.map { it.owner }.toSet())
        val line = places.filter { !it.writing }.sortedBy { it.job.submittedAtMs + PATIENCE * cost(it) }
        val first = line.distinctBy { it.owner }.sortedBy { unreadSince.getOrPut(it.owner) { now } + PATIENCE * cost(it) }
        firsts = first.toSet()
        return first to line - firsts
    }

    /**
     * What it takes to read the rest of a prompt, in time of the phone. More for a key that had
     * more of the phone than the others, but by less than what was read for it: one that was
     * begun is read to its end, for in slices taken in turn all would be ready only with the last.
     * [PATIENCE] times this against the time waited says whose turn it is, so each one's comes.
     */
    private fun readingCost(): (Sequence) -> Double {
        val least = all.minOf { served.getValue(it.owner) }
        return { pace.msFor(left(it)) + OWED_WEIGHT * (served.getValue(it.owner) - least).coerceAtMost(MOST_LEAD_MS) }
    }

    /** Whether the key of [reader] had no more of the phone than some other key that is being written to, if there is one. */
    private fun mayDelay(reader: Sequence, writers: List<Sequence>): Boolean {
        val others = writers.filter { it.owner != reader.owner }
        return others.isEmpty() || others.any { served.getValue(it.owner) >= served.getValue(reader.owner) }
    }

    /** A step being put together: [room] is how many more tokens it takes. */
    private inner class Plan(private val order: List<Sequence>, private var room: Int) {
        val parts = ArrayList<Part>()

        /** Those there was no memory for. */
        val starved = HashSet<Sequence>()
        private val rank = order.withIndex().associate { it.value to it.index }

        /** Adds the next tokens of [sequence], at [most] so many, unless it has some already; returns how many. */
        fun add(sequence: Sequence, most: Int = room): Int {
            // It may have given up its place for one before it in this very step.
            val free = if (parts.size < session.maxStepPicks) minOf(room, most) else 0
            if (free <= 0 || sequence.placeSince == 0L || parts.any { it.sequence === sequence }) return 0
            val run = run(sequence, free) { pushOutBehind(sequence) || listener.needsMemory(sequence.job) }
            if (run == null) {
                starved += sequence
            } else {
                parts += Part(sequence, run)
                room -= run.tokens.size
            }
            return run?.tokens?.size ?: 0
        }

        /** Takes the memory of the last in line behind [sequence], out of this step too; false when nobody there holds any. */
        private fun pushOutBehind(sequence: Sequence): Boolean {
            val last = order.asReversed().firstOrNull { rank.getValue(it) > rank.getValue(sequence) && it.holds } ?: return false
            parts.firstOrNull { it.sequence === last }?.let {
                pool.freeState(it.run.keepIn)
                room += it.run.tokens.size
                parts -= it
            }
            last.placeSince = 0
            drop(last)
            return true
        }
    }

    /** The next tokens of [sequence], [most] of them, with pages to hold them; null when there is no memory for even one. */
    private fun run(sequence: Sequence, most: Int, makeRoom: () -> Boolean): StepRun? {
        val count = hold(sequence, most, makeRoom)
        if (count <= 0) return null
        val size = session.pageTokens
        val end = sequence.read + count
        val keep = keepAt(sequence, end)
        return StepRun(
            tokens = sequence.tokens.slice(sequence.read, end),
            position = sequence.read,
            pages = IntArray((end + size - 1) / size) { sequence.blocks[it].page },
            state = sequence.state,
            pick = if (end == sequence.tokens.size) Pick(sequence.temperature, sequence.random.nextFloat()) else null,
            keepAfter = if (keep.second >= 0) keep.first - sequence.read else 0,
            keepIn = keep.second,
        )
    }

    /** Gets memory for the next [most] tokens of [sequence], and says for how many there was any. */
    private fun hold(sequence: Sequence, most: Int, makeRoom: () -> Boolean): Int {
        fun <T : Any> insist(attempt: () -> T?): T? {
            while (true) {
                attempt()?.let { return it }
                if (!makeRoom()) return null
            }
        }
        if (session.stateBytes > 0 && sequence.state < 0) {
            sequence.state = insist { pool.state().takeIf { it >= 0 } } ?: return 0
        }
        if (!sequence.writing) resume(sequence)
        val count = minOf(sequence.unread, most)
        val held = { sequence.blocks.size * session.pageTokens - sequence.read }
        while (held() < count) sequence.blocks += insist { pool.page() } ?: break
        return minOf(count, held())
    }

    /** Goes on from pages that are already known, those another request finished a moment ago included. */
    private fun resume(sequence: Sequence) {
        if (sequence.read % session.pageTokens != 0 || sequence.known * session.pageTokens != sequence.read) return
        val parent = sequence.blocks.getOrNull(sequence.known - 1)?.id ?: pool.root(sequence.owner)
        // A page set aside by a step that found no room for its tokens goes back first.
        while (sequence.blocks.size > sequence.known) pool.release(listOf(sequence.blocks.removeAt(sequence.blocks.lastIndex)))
        val found = pool.take(parent, sequence.tokens, sequence.read)
        if (found.isEmpty()) return
        sequence.blocks += found
        sequence.known += found.size
        sequence.read += found.size * session.pageTokens
        if (!sequence.dropped) sequence.reused += found.size * session.pageTokens
        if (session.stateBytes > 0) session.copyState(found.last().state, sequence.state)
    }

    /**
     * Where before [end] this step should keep a copy of the state, and in which: at the end of
     * the prompt, where the next question of the same conversation departs, every
     * [STATE_EVERY] pages of a long one, and at the newest page of a reply. A state is worth
     * more than a page in memory (LFM2.5 1.2B: 164 KB against 104 KB), so not at every one.
     */
    private fun keepAt(sequence: Sequence, end: Int): Pair<Int, Int> {
        val size = session.pageTokens
        val edge = end / size * size
        if (session.stateBytes == 0L || edge <= sequence.read) return NO_COPY
        val last = (sequence.tokens.size - 1) / size * size
        val at = when {
            sequence.writing || edge == last -> edge
            else -> (edge / (size * STATE_EVERY) * (size * STATE_EVERY)).takeIf { it > sequence.read } ?: return NO_COPY
        }
        return at to pool.state()
    }

    private fun settle(part: Part) {
        val sequence = part.sequence
        val run = part.run
        val size = session.pageTokens
        val wasWriting = sequence.writing
        val keptAt = sequence.read + run.keepAfter
        sequence.read += run.tokens.size
        if (sequence.job.request.reportProgress && sequence.firstTokenAtMs == 0L) {
            val read = sequence.charsIn(sequence.read)
            sequence.job.emit(JobEvent.Progress(read, sequence.text.length, sequence.reused, clock() - sequence.startedAtMs))
        }
        while ((sequence.known + 1) * size <= sequence.read) {
            val index = sequence.known++
            val block = sequence.blocks[index]
            val keeps = run.keepAfter > 0 && (index + 1) * size == keptAt
            if (keeps) block.state = run.keepIn
            val parent = if (index == 0) pool.root(sequence.owner) else sequence.blocks[index - 1].id
            val learned = pool.learn(block, parent, sequence.tokens.slice(index * size, (index + 1) * size))
            sequence.blocks[index] = learned
            if (keeps && wasWriting) {
                sequence.newest?.let { old ->
                    pool.freeState(old.state)
                    old.state = PagePool.NONE
                }
                sequence.newest = learned
            }
        }
    }

    private fun accept(sequence: Sequence, token: Int) {
        val now = clock()
        if (sequence.firstTokenAtMs == 0L) sequence.firstTokenAtMs = now
        val previous = sequence.tokens[sequence.tokens.size - 1]
        sequence.tokens.add(token)
        val fragment = sequence.pending.add(session.decode(previous, token))
        val markers = sequence.job.prompt.template?.stopMarkers.orEmpty()
        // An end the template does not name is not text: nobody asked to read `<|end_of_text|>`.
        val ends = token in session.endTokens
        val silent = ends && markers.none { fragment.endsWith(it) }
        if (!silent) {
            val out = sequence.pipeline.accept(fragment)
            if (!out.isEmpty) sequence.job.emit(JobEvent.Delta(out.content, out.reasoning))
        }
        sequence.full = window != null && sequence.tokens.size >= window
        if (ends || sequence.pipeline.shouldStop || sequence.full) finish(sequence)
    }

    private fun finish(sequence: Sequence) {
        leave(sequence)
        alone(sequence) { listener.finished(sequence) }
    }

    private fun fail(sequence: Sequence, kind: FailureKind, message: String) {
        leave(sequence)
        listener.failed(sequence, kind, message)
    }

    private fun leave(sequence: Sequence) {
        all.remove(sequence)
        left.remove(sequence)
        drop(sequence)
    }

    /** Lets go of what [sequence] holds. Its full pages stay known, so going on may cost little. */
    private fun drop(sequence: Sequence) {
        pool.release(sequence.blocks)
        pool.freeState(sequence.state)
        sequence.blocks.clear()
        sequence.known = 0
        sequence.read = 0
        sequence.state = PagePool.NONE
        sequence.newest = null
        sequence.dropped = true
    }

    /** Every token costs about the same whoever it is for; choosing one out of the vocabulary adds about a quarter (Llama 3.2 1B: 0.26 of 1.2 billion weights). */
    private val Part.weight: Double get() = run.tokens.size + if (run.pick != null) PICK_WEIGHT else 0.0

    private companion object {
        const val TOO_LARGE = "The prompt does not fit in the memory this phone has left."
        const val STATE_EVERY = 8

        /** What each conversation may grow by before a newer one is pushed out again: 128 tokens. */
        const val GROWTH_PAGES = 8
        const val PICK_WEIGHT = 0.25

        /** Who came first, also of two in the same millisecond. */
        private val ORDER = compareBy<Job>({ it.submittedAtMs }, { it.id })

        /** How far behind the least served key a returning one starts, in time of the phone. */
        const val MOST_OWED_MS = 2_000.0

        /** How long a step may take when nobody is waiting for a word, which is how long a new request waits to be seen. */
        const val READ_ALONE_MS = 1_000L

        /** The least of a prompt read in a step, however slow the phone: a new request must get on. */
        const val LEAST_READ = 16

        /** How many times its own reading time a prompt may be passed over for shorter ones. */
        const val PATIENCE = 4

        /** How much a key's lead over the least served one counts as reading time. Below 1, see [readingCost]. */
        const val OWED_WEIGHT = 0.5

        /**
         * The most of that lead that counts, in time of the phone. It grows for as long as the server is busy, and
         * without a bound a key that asked much would wait minutes for the answer to one line.
         */
        const val MOST_LEAD_MS = 10_000.0
        val NO_COPY = 0 to PagePool.NONE
    }
}

/** What a step costs on this phone now: a part of its own and a part for each token, from the last steps' times. */
internal class Pace {
    private var weight = 0.0
    private var tokens = 0.0
    private var ms = 0.0
    private var squares = 0.0
    private var products = 0.0

    fun learn(count: Int, tookMs: Long) {
        weight = weight * MEMORY + 1
        tokens = tokens * MEMORY + count
        ms = ms * MEMORY + tookMs
        squares = squares * MEMORY + count.toDouble() * count
        products = products * MEMORY + count.toDouble() * tookMs
    }

    fun msFor(count: Int): Double {
        val (fixed, each) = line()
        return fixed + each * count
    }

    fun tokensIn(limitMs: Long): Int {
        val (fixed, each) = line()
        return ((limitMs - fixed) / each).toInt()
    }

    /** The least squares line, held between two sane slopes: steps that were all alike say nothing about the slope. */
    private fun line(): Pair<Double, Double> {
        if (weight == 0.0 || ms <= 0) return 0.0 to FIRST_GUESS_MS
        val meanTokens = tokens / weight
        val meanMs = ms / weight
        val spread = squares / weight - meanTokens * meanTokens
        val usual = meanMs / (meanTokens + FIXED_IN_TOKENS)
        val least = maxOf(usual / 2, meanMs / (meanTokens + MOST_FIXED_IN_TOKENS))
        val each = if (spread < 1) usual else ((products / weight - meanTokens * meanMs) / spread).coerceIn(least, meanMs / meanTokens)
        return (meanMs - each * meanTokens).coerceAtLeast(0.0) to each
    }

    private companion object {
        const val MEMORY = 0.95

        /** A step's own cost, in tokens: 10 ms for one and 57 ms for 32 on an M5 makes it about 5. */
        const val FIXED_IN_TOKENS = 5.0

        /**
         * And at most. The further a long text is read, the more each token costs, so that smaller steps take as
         * long as larger ones did. The line called that a step's own cost, and as a step may take twice what one
         * token does, steps of 2.5 s went on and on beside a document of 40,000 tokens.
         */
        const val MOST_FIXED_IN_TOKENS = 20.0

        /** Until the first step: what a token of a 1B model cost a Snapdragon 8 Gen 3 in a prompt. */
        const val FIRST_GUESS_MS = 10.0
    }
}

/** Joins tokens into text: a character may be spread over several. */
internal class Utf8 {
    private var held = ByteArray(0)

    /** The whole characters there are now; the start of an unfinished one is held back. */
    fun add(bytes: ByteArray): String {
        val now = held + bytes
        // The last character begins at most three bytes before the end.
        val back = (1..minOf(LONGEST - 1, now.size)).firstOrNull { now[now.size - it].toInt() and CONTINUES_MASK != CONTINUES }
        val unfinished = back?.takeIf { length(now[now.size - it].toInt() and BYTE) > it } ?: 0
        val whole = now.size - unfinished
        held = now.copyOfRange(whole, now.size)
        return now.decodeToString(0, whole)
    }

    /** How many bytes a character takes that begins with [first]. */
    private fun length(first: Int): Int = when {
        first < CONTINUES -> 1
        first < THREE -> 2
        first < FOUR -> LONGEST - 1
        else -> LONGEST
    }

    private companion object {
        const val LONGEST = 4
        const val BYTE = 0xFF
        const val CONTINUES_MASK = 0xC0
        const val CONTINUES = 0x80
        const val THREE = 0xE0
        const val FOUR = 0xF0
    }
}
