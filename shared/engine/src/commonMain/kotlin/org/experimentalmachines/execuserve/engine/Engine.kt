package org.experimentalmachines.execuserve.engine

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.experimentalmachines.execuserve.prompt.ChatMessage
import org.experimentalmachines.execuserve.prompt.ChatRole
import org.experimentalmachines.execuserve.prompt.HistoryText
import org.experimentalmachines.execuserve.prompt.MessagePart
import org.experimentalmachines.execuserve.prompt.PromptTemplate
import org.experimentalmachines.execuserve.prompt.PromptTemplates
import org.experimentalmachines.execuserve.prompt.ToolCall
import kotlin.concurrent.Volatile
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.ExperimentalTime

/**
 * The server's scheduler and the only caller of any runtime.
 *
 * **One compute lane.** Every call into every [LlmSession] (load, prefill, generate, reset,
 * close) happens in one coroutine on [lane], which production code backs with a single
 * thread. Several models may stay resident, but requests share the compute lane. XNNPACK
 * already parallelizes each sequence, and the Android binding uses a process-wide pool;
 * independent concurrent generation needs separate backend validation. Serializing here
 * removes races on native sessions and cache records without reloading between models.
 *
 * **Everything else is off the lane and never blocks it:** admission ([submit]) and the
 * reaper that expires queued jobs, enforces deadlines and notices a wedged native call.
 * They share only the queue, under [lock], and flags that are safe to read anywhere.
 */
@OptIn(ExperimentalTime::class)
class Engine(
    private val runtime: LlmRuntime,
    private val models: ModelSource,
    private val lane: CoroutineDispatcher,
    private val scope: CoroutineScope,
    config: EngineConfig = EngineConfig(),
    private val environment: StateFlow<Environment> = MutableStateFlow(Environment()),
    private val clock: () -> Long = { Clock.System.now().toEpochMilliseconds() },
    /** Runs finished before this engine started, from the history: what each limited key already used. */
    pastRuns: List<JobRecord> = emptyList(),
    /** Called once when a native call outlives its cancellation; the platform restarts. */
    private val onWedged: () -> Unit = {},
) {
    /** Applied live; admission is decided again at once, so a raised battery floor shows. */
    @Volatile
    var config: EngineConfig = config
        set(value) {
            field = value
            onEnvironment(environment.value)
        }

    private val _status = MutableStateFlow(EngineStatus())
    val status: StateFlow<EngineStatus> = _status.asStateFlow()

    private val _records = MutableSharedFlow<JobRecord>(extraBufferCapacity = RECORD_BUFFER)

    /** Every finished request as it finishes, for whoever keeps the history. */
    val records: SharedFlow<JobRecord> = _records.asSharedFlow()

    val runtimeId: String get() = runtime.id

    // Shared between admission, the reaper and the lane; always under [lock].
    private val lock = Mutex()
    private val queue = ArrayList<Item>()
    private val perClient = HashMap<String, Int>()
    private val phoneTime = PhoneTime(pastRuns)

    /** When each client last had a turn, as a count of turns; see [pickLocked]. */
    private val lastTurn = HashMap<String, Long>()
    private var turns = 0L
    private var stopping = false

    private val wake = Channel<Unit>(Channel.CONFLATED)

    // Confined to the lane.
    private val residents = LinkedHashMap<String, Resident>()
    private val broken = HashMap<String, String>()

    // Written on the lane, read anywhere.
    @Volatile private var current: Job? = null

    @Volatile private var wedged = false

    /** Clients with a request waiting, for the running one to know whether to give way. */
    @Volatile private var waitingClients: Set<String> = emptySet()

    /** Windows of models that have been opened, for the length check at admission. */
    @Volatile private var knownWindows: Map<String, Int> = emptyMap()

    @Volatile private var meanJobMs = 5_000.0

    /**
     * The reply ledger, per model: for each recent reply this server produced, the exact
     * bytes its runtime holds for that turn (the generation opener, such as Qwen3's empty
     * `<think></think>` with reasoning off, then everything the model wrote), keyed by the
     * text an OpenAI client sends back for it (content, and tool calls in the family's
     * syntax). A client never sends those bytes back, so without this every multi-turn
     * conversation and every tool loop on Qwen3 missed the cache (measured on the emulator:
     * 0 cached of 48 and 38 prompt tokens). Written on the lane, read at admission.
     *
     * Kept per model and per client ([ledgerKey]): one key's replies never shape another
     * key's prompt, for the same reason the KV cache is not shared (see [Resident.owner]).
     */
    @Volatile private var ledgers: Map<String, List<Pair<String, LedgerEntry>>> = emptyMap()

    private fun ledgerKey(modelId: String, clientId: String) = "$modelId\u0000$clientId"

    private data class LedgerEntry(val stored: String, val reasoned: Boolean)

    private var workers: List<kotlinx.coroutines.Job> = emptyList()

    private sealed interface Item {
        class Generate(val job: Job) : Item

        class Command(val action: Action, val done: CompletableDeferred<Unit>) : Item
    }

    private sealed interface Action {
        data class Load(val entry: ModelEntry) : Action

        data class Unload(val id: String?) : Action

        /** Unloads [id] and forgets its replies: on the lane, where the reply cache is written. */
        data class Retire(val id: String) : Action

        data class EvictIdle(val force: Boolean) : Action

        data object TrimResidents : Action

        data class ForgetFailures(val keep: Set<String>) : Action

        /** Marks [id] failed with [reason], or forgets its failure when [reason] is null. */
        data class SetFailure(val id: String, val reason: String?) : Action
    }

    /** Starts the lane and its helpers. Call once. */
    fun start() {
        check(workers.isEmpty()) { "Engine already started" }
        workers = listOf(
            scope.launch(lane) { laneLoop() },
            scope.launch { reaperLoop() },
            scope.launch { environment.collect { onEnvironment(it) } },
        )
    }

    // ------------------------------------------------------------------------------------
    // Admission, off the lane
    // ------------------------------------------------------------------------------------

    /**
     * Validates, renders and queues [request], or refuses it before anything is queued.
     *
     * @throws Refusal with the reason, so the HTTP layer can answer with a real status.
     */
    suspend fun submit(request: GenerationRequest): Job = counted { admit(request) }

    /**
     * Refuses [client] when its phone time is used up. [submit] checks again; this is for the
     * HTTP layer to say so before it reads a body it would only throw away.
     */
    suspend fun requireTime(client: ClientId) = counted { lock.withLock { requireTimeLocked(client) } }

    /** What is left of [client]'s phone time, or null when it has no limit. */
    suspend fun timeLeftMs(client: ClientId): Long? = client.hourlyMs?.let { hourly -> lock.withLock { phoneTime.leftMs(client.id, hourly, clock()) } }

    private fun requireTimeLocked(client: ClientId) {
        val hourly = client.hourlyMs ?: return
        val wait = phoneTime.waitMs(client.id, hourly, clock())
        if (wait > 0) throw Refusal.OutOfTime(outOfTime(hourly, wait), wait)
    }

    private fun outOfTime(hourlyMs: Long, waitMs: Long): String {
        val seconds = (waitMs + Units.MS_PER_SECOND - 1) / Units.MS_PER_SECOND
        val wait = if (seconds < SECONDS_PER_MINUTE) "$seconds s" else "${(seconds + SECONDS_PER_MINUTE - 1) / SECONDS_PER_MINUTE} min"
        return "This key has used its phone time (${hourlyMs / Units.MS_PER_MINUTE} minutes an hour). Try again in $wait."
    }

    private inline fun <T> counted(admission: () -> T): T {
        try {
            return admission()
        } catch (refusal: Refusal) {
            _status.update { it.copy(totals = it.totals.copy(refused = it.totals.refused + 1)) }
            throw refusal
        }
    }

    private suspend fun admit(request: GenerationRequest): Job {
        val cfg = config
        val entry = models.resolve(request.model)
            ?: throw Refusal.UnknownModel(request.model, models.all().map { it.id })
        _status.value.broken[entry.id]?.let { reason ->
            throw Refusal.Unavailable("'${entry.id}' failed to load: $reason")
        }
        request.maxTokens?.let { if (it <= 0) throw Refusal.Invalid("max_tokens must be positive", "max_tokens") }
        request.temperature?.let {
            if (it < 0f || it > 2f) throw Refusal.Invalid("temperature must be between 0 and 2", "temperature")
        }
        val prompt = prepare(entry, request)
        refusalFor(environment.value, cfg)?.let { throw it }

        val job = lock.withLock {
            if (stopping) throw Refusal.Unavailable("The server is stopping.")
            if (entry.id in retiring) throw Refusal.UnknownModel(request.model, models.all().map { it.id } - retiring)
            requireTimeLocked(request.client)
            val waiting = queue.count { it is Item.Generate }
            if (waiting >= cfg.maxQueued) {
                throw Refusal.QueueFull(
                    "The queue is full ($waiting waiting). Retry shortly.",
                    retryAfterMs(waiting),
                )
            }
            val mine = perClient[request.client.id] ?: 0
            if (mine >= cfg.maxPerClient) {
                throw Refusal.ClientLimit(
                    "This client already has $mine requests waiting or running (limit ${cfg.maxPerClient}).",
                    retryAfterMs(waiting),
                )
            }
            val created = Job(newId(), request, entry, prompt, clock(), cfg.eventBuffer)
            queue += Item.Generate(created)
            perClient[request.client.id] = mine + 1
            publishQueueLocked()
            created
        }
        wake.trySend(Unit)
        return job
    }

    /** Every installed model. */
    fun installed(): List<ModelEntry> = models.all()

    /** The installed model a client means by [name], if exactly one. */
    fun resolve(name: String): ModelEntry? = models.resolve(name)

    /** The chat template [entry] is rendered with, or null for raw prompts only. */
    fun templateFor(entry: ModelEntry): PromptTemplate? = PromptTemplates.forModel(entry.family ?: entry.files.model.substringAfterLast('/'))

    /** Makes [modelName] resident, waiting for the lane like any request. */
    suspend fun load(modelName: String) {
        val entry = models.resolve(modelName)
            ?: throw Refusal.UnknownModel(modelName, models.all().map { it.id })
        command(Action.Load(entry))
    }

    /** Unloads [modelName], or every model when null. */
    suspend fun unload(modelName: String?) {
        val id = modelName?.let { name ->
            (models.resolve(name) ?: throw Refusal.UnknownModel(name, models.all().map { it.id })).id
        }
        command(Action.Unload(id))
    }

    /**
     * Stops serving [modelName] for good, before its files are deleted: new requests for it
     * are refused, waiting ones fail, a running one is cancelled, and it leaves memory. Between
     * an unload and the deletion a request could otherwise load it again from files about to
     * disappear (codex review).
     */
    suspend fun retire(modelName: String) {
        val entry = models.resolve(modelName) ?: return
        lock.withLock {
            retiring = retiring + entry.id
            queue.forEach { if (it is Item.Generate && it.job.model.id == entry.id) it.job.cancel(FailureKind.CANCELLED) }
        }
        current?.takeIf { it.model.id == entry.id }?.cancel(FailureKind.CANCELLED)
        wake.trySend(Unit)
        command(Action.Retire(entry.id))
    }

    /** Serves [modelName] again: its files are gone and a new install may take the id (codex review). */
    fun unretire(modelName: String) {
        retiring = retiring - modelName
    }

    /** Models being deleted: refused by every path that could open them. */
    @Volatile
    private var retiring = emptySet<String>()

    /** Frees memory: idle models without waiting requests, or all of them when [force]d. */
    suspend fun evictIdle(force: Boolean) = command(Action.EvictIdle(force))

    /**
     * Forgets load failures, after the model files were replaced, except those of [keep]: in
     * one step, so no request can slip in between forgetting one and recording it again.
     */
    suspend fun forgetFailures(keep: Set<String> = emptySet()) = command(Action.ForgetFailures(keep))

    /**
     * Marks [id] as failed, as a load failure would: it is refused with [reason] until
     * [forgetFailures]. For a failure the engine could not see, such as the system killing the
     * process while the model ran. Null forgets [id]'s failure alone, so a deliberate retry
     * reaches the runtime again.
     */
    suspend fun recordFailure(id: String, reason: String?) = command(Action.SetFailure(id, reason))

    /**
     * Queues [action] for the lane and waits for it. Commands share the request queue's bound,
     * and a caller that leaves before the lane reaches its command takes the command with it:
     * otherwise a client could pile up loads and unloads behind a long reply and drop the
     * connections, and the lane would still run every one.
     */
    private suspend fun command(action: Action) {
        val item = Item.Command(action, CompletableDeferred())
        lock.withLock {
            if (stopping) throw Refusal.Unavailable("The server is stopping.")
            val waiting = queue.count { it is Item.Command }
            if (waiting >= config.maxQueued) {
                throw Refusal.QueueFull("$waiting model commands are already waiting. Retry shortly.", retryAfterMs(waiting))
            }
            queue += item
        }
        wake.trySend(Unit)
        try {
            item.done.await()
        } catch (cancelled: CancellationException) {
            withContext(NonCancellable) {
                lock.withLock { queue.remove(item) }
            }
            throw cancelled
        }
    }

    /** Cancels one job by id, queued or running. */
    suspend fun cancel(jobId: String) {
        current?.takeIf { it.id == jobId }?.cancel(FailureKind.CANCELLED)
        lock.withLock {
            queue.forEach { if (it is Item.Generate && it.job.id == jobId) it.job.cancel(FailureKind.CANCELLED) }
        }
        wake.trySend(Unit)
    }

    /**
     * Closes admission, fails whatever is queued, gives the running job [graceMs] to finish,
     * cancels it, and closes every model. The engine cannot be restarted.
     */
    suspend fun stop(graceMs: Long = 5_000) {
        val dropped = lock.withLock {
            stopping = true
            queue.toList().also {
                queue.clear()
                perClient.clear()
                publishQueueLocked()
            }
        }
        dropped.forEach { item ->
            when (item) {
                is Item.Generate -> fail(item.job, FailureKind.SHUTTING_DOWN, "The server is stopping.")
                // Never ran: said so, not acknowledged as if it had (codex review).
                is Item.Command -> item.done.completeExceptionally(Refusal.Unavailable("The server is stopping."))
            }
        }
        _status.update { it.copy(admission = Admission.STOPPED) }
        val until = clock() + graceMs
        while (current != null && clock() < until) delay(POLL_MS)
        current?.cancel(FailureKind.SHUTTING_DOWN)
        withTimeoutOrNull(config.wedgeGraceMs) {
            withContext(lane) {
                residents.values.toList().forEach(::evict)
                publishResidents()
            }
        }
        workers.forEach { it.cancel() }
        _status.update { it.copy(lane = LaneState.STOPPED, admission = Admission.STOPPED, running = null) }
    }

    // ------------------------------------------------------------------------------------
    // Preparation, off the lane: pure text work, done before queueing so a bad request is
    // refused with a status instead of discovered by the lane.
    // ------------------------------------------------------------------------------------

    /**
     * The prompt [request] would feed, rendered by the model's template and checked the same
     * way, without queueing anything: what a client compares against its own rendering when
     * a turn misses the cache. The canonical rendering, not the reply ledger's, so nothing
     * one key sent shapes what another key is shown.
     *
     * @throws Refusal as [submit] would.
     */
    fun render(request: GenerationRequest, checkWindow: Boolean = true): String {
        val entry = models.resolve(request.model) ?: throw Refusal.UnknownModel(request.model, models.all().map { it.id })
        return prepare(entry, request.copy(client = ClientId(RENDER_ONLY, RENDER_ONLY)), checkWindow).text
    }

    private fun prepare(entry: ModelEntry, request: GenerationRequest, checkWindow: Boolean = true): PreparedPrompt {
        val template = templateFor(entry)
        val bos = template?.bosToken?.takeUnless { runtime.tokenizerAddsBos(entry.files) }.orEmpty()
        val prepared = when (val input = request.input) {
            is PromptInput.Chat -> {
                template ?: throw Refusal.Unsupported(
                    "'${entry.id}' has no chat template this server knows (it renders " +
                        PromptTemplates.known.joinToString(", ") +
                        "). Send a raw prompt to /v1/completions instead.",
                    "messages",
                )
                if (input.messages.isEmpty()) throw Refusal.Invalid("messages must not be empty", "messages")
                if (input.tools.isNotEmpty() && !template.supportsTools) {
                    throw Refusal.Unsupported("The chat format of '${entry.id}' cannot express tools.", "tools")
                }
                val thinking = input.thinking ?: config.defaultThinking ?: template.supportsThinking
                val text = try {
                    bos + template.render(input.messages, input.tools, thinking)
                } catch (invalid: IllegalArgumentException) {
                    throw Refusal.Invalid(invalid.message ?: "These messages cannot be rendered", "messages")
                }
                val substituted = substituted(ledgerKey(entry.id, request.client.id), input)
                val verbatim = substituted?.let { runCatching { bos + template.render(it, input.tools, thinking) }.getOrNull() }
                PreparedPrompt(
                    text = text,
                    chat = true,
                    template = template,
                    toolsOffered = input.tools.isNotEmpty(),
                    startsInThought = text.endsWith("<think>\n"),
                    verbatim = verbatim?.takeIf { it != text },
                    chatInput = input,
                    verbatimMessages = substituted,
                    thinking = thinking,
                    bos = bos,
                )
            }
            is PromptInput.Raw -> {
                if (input.text.isEmpty()) throw Refusal.Invalid("prompt must not be empty", "prompt")
                val text = if (bos.isNotEmpty() && !input.text.startsWith(bos)) bos + input.text else input.text
                PreparedPrompt(text, chat = false, template = template, toolsOffered = false, startsInThought = false)
            }
        }
        val window = entry.contextLength ?: knownWindows[entry.id]
        // Six characters a token is more than any shipped tokenizer averages on prose, so
        // a prompt refused here would certainly not have fitted. Anything closer is left to
        // the runtime, which knows; the estimate must never refuse what would have run.
        if (checkWindow && window != null && prepared.text.length / GENEROUS_CHARS_PER_TOKEN >= window) {
            throw Refusal.TooLong(
                "This prompt is about ${prepared.text.length / CHARS_PER_TOKEN} tokens; " +
                    "'${entry.id}' was exported with a $window-token window.",
            )
        }
        return prepared
    }

    /**
     * [input]'s messages with each reply this server recognises written back as the bytes
     * its runtime holds, or null when none is recognised. Reasoning is written back only
     * where Qwen's own template keeps it (after the latest question, as in a tool loop)
     * unless the user opted in.
     */
    private fun substituted(ledgerKey: String, input: PromptInput.Chat): List<ChatMessage>? {
        val ledger = ledgers[ledgerKey]?.toMap() ?: return null
        val latestQuestion = input.messages.indexOfLast { it.role == ChatRole.USER }
        var changed = false
        val messages = input.messages.mapIndexed { index, message ->
            if (message.role != ChatRole.ASSISTANT) return@mapIndexed message
            val known = ledger[message.text] ?: return@mapIndexed message
            if (known.reasoned && index < latestQuestion && !config.keepReasoningInHistory) return@mapIndexed message
            changed = true
            ChatMessage(ChatRole.ASSISTANT, listOf(MessagePart.Text(known.stored)))
        }
        return messages.takeIf { changed }
    }

    /** Records what the runtime holds for the reply just finished. See [ledgers]. */
    private fun learn(
        ledgerKey: String,
        prompt: PreparedPrompt,
        rendered: String,
        messages: List<ChatMessage>,
        raw: String,
        content: String,
        calls: List<ToolCall>,
        reasoned: Boolean,
    ) {
        val input = prompt.chatInput ?: return
        val template = prompt.template ?: return
        // The opener is what the generation prompt wrote after the assistant header, found
        // as the part of this prompt a rendering with one more (probe) turn does not share.
        val probe = runCatching {
            prompt.bos + template.render(
                messages + ChatMessage.text(ChatRole.ASSISTANT, PROBE) + ChatMessage.text(ChatRole.USER, "x"),
                input.tools,
                prompt.thinking,
            )
        }.getOrNull() ?: return
        val opener = rendered.substring(rendered.commonPrefixWith(probe).length)
        if (opener.length > MAX_OPENER_CHARS || PROBE in opener) return
        val key = HistoryText.of(content, calls, template)
        val entry = key to LedgerEntry(opener + raw, reasoned)
        val kept = ledgers[ledgerKey].orEmpty().filter { it.first != key }
        // The most recently used buckets only: one per model and key, and keys and models
        // come and go, so the map itself is bounded too (codex review).
        val updated = (ledgers - ledgerKey) + (ledgerKey to (listOf(entry) + kept).take(LEDGER_SIZE))
        ledgers = if (updated.size > MAX_LEDGERS) updated.entries.drop(updated.size - MAX_LEDGERS).associate { it.toPair() } else updated
    }

    // ------------------------------------------------------------------------------------
    // The lane
    // ------------------------------------------------------------------------------------

    private suspend fun laneLoop() {
        while (true) {
            val item = next()
            // Nothing a model does may end the lane: a surprise here fails one job, and the
            // next one runs.
            try {
                when (item) {
                    is Item.Generate -> runJob(item.job)
                    is Item.Command -> runCommand(item)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (surprise: Throwable) {
                if (item is Item.Generate) {
                    fail(item.job, FailureKind.RUNTIME, surprise.message ?: surprise::class.simpleName ?: "error")
                }
            }
        }
    }

    private suspend fun next(): Item {
        while (true) {
            val picked = lock.withLock {
                purgeLocked(clock())
                pickLocked(clock())?.also {
                    queue.remove(it)
                    if (it is Item.Generate) {
                        current = it.job
                        lastTurn[it.job.request.client.id] = ++turns
                    }
                    publishQueueLocked()
                }
            }
            if (picked != null) return picked
            wake.receive()
        }
    }

    /**
     * Commands go in arrival order. Clients take turns: the next request is the oldest one of
     * the client whose last turn began longest ago, one that has had none first, so a client
     * with many requests waiting does not hold up the others. In that order, the first whose
     * model is already resident goes, unless the first of all has waited past the affinity
     * limit: a preference that stops two clients on two models from reloading on every
     * request, with a bound on how long it may pass anyone over.
     */
    private fun pickLocked(now: Long): Item? {
        val head = queue.firstOrNull() ?: return null
        if (head is Item.Command) return head
        // A stable sort: a client's own requests, and clients that have had no turn, stay in arrival order.
        val order = queue.filterIsInstance<Item.Generate>().sortedBy { lastTurn[it.job.request.client.id] ?: 0 }
        val next = order.first()
        if (now - next.job.submittedAtMs >= config.maxAffinityWaitMs) return next
        return order.firstOrNull { it.job.model.id in residents } ?: next
    }

    /** Fails queued jobs that were cancelled or waited too long. Under [lock]. */
    /** Fails queued jobs that were cancelled or waited too long; true when it removed any. */
    private fun purgeLocked(now: Long): Boolean {
        val cfg = config
        var purged = false
        val iterator = queue.iterator()
        while (iterator.hasNext()) {
            val item = iterator.next() as? Item.Generate ?: continue
            val job = item.job
            val waited = now - job.submittedAtMs
            val reason = when {
                job.cancelled != null -> job.cancelled!! to "Cancelled while queued."
                waited >= cfg.queueTimeoutMs ->
                    FailureKind.QUEUE_TIMEOUT to
                        "Waited ${waited / Units.MS_PER_SECOND} s for the model without reaching it."
                else -> null
            } ?: continue
            iterator.remove()
            releaseLocked(job)
            fail(job, reason.first, reason.second)
            purged = true
        }
        if (purged) publishQueueLocked()
        return purged
    }

    private fun releaseLocked(job: Job) {
        val id = job.request.client.id
        val left = (perClient[id] ?: 1) - 1
        if (left <= 0) perClient.remove(id) else perClient[id] = left
    }

    /**
     * Charges [job] for the time it held the lane, before the next one is picked, and refuses
     * whatever else its client has waiting when that used up its phone time. Under [lock].
     */
    private fun chargeLocked(job: Job, startedAtMs: Long) {
        val client = job.request.client
        val now = clock()
        phoneTime.charge(client.id, now, now - startedAtMs)
        val hourly = client.hourlyMs ?: return
        val wait = phoneTime.waitMs(client.id, hourly, now)
        if (wait <= 0) return
        queue.filterIsInstance<Item.Generate>().filter { it.job.request.client.id == client.id }.forEach { waiting ->
            queue.remove(waiting)
            releaseLocked(waiting.job)
            fail(waiting.job, FailureKind.OUT_OF_TIME, outOfTime(hourly, wait), wait)
        }
    }

    private suspend fun runJob(job: Job) {
        val started = clock()
        job.startedAtMs = started
        try {
            job.cancelled?.let { return fail(job, it, "Cancelled before it started.") }
            val loadStarted = clock()
            val opening = job.model.id !in residents
            val resident = try {
                residentFor(job.model)
            } catch (failure: RuntimeFailure) {
                return fail(job, FailureKind.MODEL_UNAVAILABLE, failure.message ?: "The model could not be loaded.")
            }
            // Zero unless this request paid for the open: a resident model costs nothing here.
            val loadMs = if (opening) clock() - loadStarted else 0
            job.emit(JobEvent.Started(job.model.id, started - job.submittedAtMs, loadMs))
            generate(job, resident, started - job.submittedAtMs, loadMs)
        } catch (cancelled: CancellationException) {
            fail(job, FailureKind.SHUTTING_DOWN, "The server is stopping.")
            throw cancelled
        } finally {
            current = null
            withContext(NonCancellable) {
                lock.withLock {
                    releaseLocked(job)
                    chargeLocked(job, started)
                    publishQueueLocked()
                }
            }
            trimResidents()
            setLane(LaneState.IDLE, running = null)
            publishResidents()
            meanJobMs = meanJobMs * (1 - EWMA) + (clock() - started) * EWMA
        }
    }

    private fun generate(job: Job, resident: Resident, queueMs: Long, loadMs: Long) {
        val prompt = job.prompt
        val session = resident.session
        val markers = prompt.template?.stopMarkers.orEmpty()

        // The sequence cache. An extension is fed as a suffix only when the boundary sits
        // right before a special token, which tokenizes the same whether split there or
        // not; anything else starts from zero. See ARCHITECTURE.md, "The sequence cache".
        val held = resident.fedText
        fun extendsCache(text: String) = prompt.chat &&
            // Only the key whose turn the runtime holds may continue it: another key would
            // learn from cached_tokens and the first token's time what that turn began with.
            resident.owner == job.request.client.id &&
            held.isNotEmpty() &&
            text.length > held.length &&
            text.startsWith(held) &&
            markers.any { text.startsWith(it, held.length) }
        // The ledger's rendering is used only when it is what makes the cache hit.
        val verbatim = prompt.verbatim?.takeIf { extendsCache(it) }
        val useVerbatim = verbatim != null
        val text = verbatim ?: prompt.text
        val extending = useVerbatim || extendsCache(text)
        resident.fedText = ""
        val reused = if (extending) resident.heldTokens else 0
        var fresh = if (extending) text.substring(held.length) else text

        var fedChars = 0
        var fedMs = 0L
        var prefillStarted = 0L
        val totalChars = fresh.length
        fun currentProgress(tokens: Int = 0, firstToken: Long = 0) = running(job, tokens, reused, firstToken).copy(
            prefillStartedAtMs = prefillStarted,
            promptChars = totalChars,
            prefilledChars = if (firstToken > 0) totalChars else fedChars,
        )
        try {
            if (!extending) {
                if (resident.dirty) session.reset()
                resident.dirty = false
                resident.heldTokens = 0
            }
            prefillStarted = clock()
            setLane(LaneState.PREFILLING, running = currentProgress())
            val total = fresh.length
            val readingSince = prefillStarted
            fun progress() {
                setLane(LaneState.PREFILLING, running = currentProgress())
                if (job.request.reportProgress) job.emit(JobEvent.Progress(total - fresh.length, total, reused, clock() - readingSince))
            }
            progress()
            while (fresh.length > resident.callChars) {
                job.cancelled?.let { return fail(job, it, cancelMessage(it)) }
                val piece = warmPiece(fresh, resident.callChars)
                val before = clock()
                resident.dirty = true
                session.prefill(piece)
                fedMs += clock() - before
                fedChars += piece.length
                fresh = fresh.substring(piece.length)
                progress()
            }
        } catch (overflow: ContextOverflow) {
            return fail(job, FailureKind.CONTEXT_OVERFLOW, overflow.message ?: "The prompt does not fit.")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // A runtime that failed mid-prefill, or could not reset, holds an unknown state.
            evict(resident)
            return fail(job, FailureKind.RUNTIME, failure.message ?: "The runtime failed.")
        }
        job.cancelled?.let { return fail(job, it, cancelMessage(it)) }

        val window = resident.window
        val budget = minOf(job.request.maxTokens ?: Int.MAX_VALUE, window ?: Int.MAX_VALUE)
        val pipeline = TokenPipeline(markers, job.request.stop, budget, prompt.startsInThought, prompt.toolsOffered)
        val temperature = job.request.temperature ?: config.defaultTemperature
        val generateStarted = clock()
        var firstTokenAt = 0L
        var lastProgressAt = 0L
        var windowFilled = false
        // generate() evaluates the remaining prompt before it produces its first token.
        setLane(LaneState.PREFILLING, running = currentProgress())
        resident.dirty = true

        val outcome = try {
            session.generate(fresh, temperature) { fragment ->
                val now = clock()
                if (firstTokenAt == 0L) {
                    firstTokenAt = now
                    setLane(LaneState.GENERATING, running = currentProgress(firstToken = firstTokenAt))
                }
                val out = pipeline.accept(fragment)
                if (!out.isEmpty) job.emit(JobEvent.Delta(out.content, out.reasoning))
                if (givesWay(job, now - firstTokenAt)) pipeline.cutHere()
                if (now - lastProgressAt >= PROGRESS_MS) {
                    lastProgressAt = now
                    _status.update { it.copy(running = currentProgress(pipeline.tokens, firstTokenAt)) }
                }
                // The only place stop() is called: inside the running generation's own
                // callback, so it cannot reach any other job. Re-issued on every token
                // because the runner clears its flag when its loop starts.
                if (job.cancelled != null || pipeline.shouldStop) session.stop()
            }
        } catch (overflow: ContextOverflow) {
            if (pipeline.tokens == 0) {
                return fail(job, FailureKind.CONTEXT_OVERFLOW, overflow.message ?: "The prompt does not fit.")
            }
            windowFilled = true
            RuntimeOutcome()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            // A native generate that failed leaves state nobody can vouch for: reopen it.
            evict(resident)
            publishResidents()
            return fail(job, FailureKind.RUNTIME, failure.message ?: "The runtime failed.")
        }
        val finished = clock()

        val (tail, calls) = pipeline.finish()
        if (!tail.isEmpty) job.emit(JobEvent.Delta(tail.content, tail.reasoning))
        job.cancelled?.let { return fail(job, it, cancelMessage(it)) }

        // Accounting. The runtime's own position after the prompt is the exact count, however
        // the text was split. Without it the call's own prompt is counted, and text fed ahead
        // is estimated at that call's characters-per-token rate, since there is no tokenizer
        // on this side of the runtime.
        // Asked only then: with nothing fed ahead the runtime's own count is the whole of it.
        val exact = if (fedChars == 0) null else session.promptEnd?.takeIf { firstTokenAt > 0 && it > reused }
        val tailTokens = outcome.promptTokens.takeIf { it > 0 } ?: (fresh.length / CHARS_PER_TOKEN).coerceAtLeast(1)
        val aheadTokens = if (fedChars == 0) 0 else (fedChars.toLong() * tailTokens / fresh.length.coerceAtLeast(1)).toInt()
        val promptTokens = exact ?: (reused + aheadTokens + tailTokens)
        val completionTokens = maxOf(pipeline.tokens, outcome.generatedTokens - pipeline.late)
        // The last token sampled is never fed back: a stop or an end ends the loop first.
        resident.heldTokens = promptTokens + (completionTokens - 1).coerceAtLeast(0)
        if (window != null && resident.heldTokens >= window - 1) windowFilled = true

        // Kept only after the template's own end marker, when the runtime is known to hold
        // exactly the prompt and the reply (the unfed end token is re-fed by the next turn).
        val clean = prompt.chat && pipeline.endedOnMarker && pipeline.markerAlone && !pipeline.cut
        if (clean) {
            resident.fedText = text + pipeline.rawAnswer
            resident.owner = job.request.client.id
        }

        val finish = when {
            calls.isNotEmpty() -> FinishReason.TOOL_CALLS
            pipeline.endedOnMarker || pipeline.endedOnStop -> FinishReason.STOP
            pipeline.cut || windowFilled -> FinishReason.LENGTH
            else -> FinishReason.STOP
        }
        val prefillMs = fedMs + (outcome.prefillMs.takeIf { it > 0 } ?: ((firstTokenAt.takeIf { it > 0 } ?: finished) - generateStarted))
        val decodeMs = outcome.decodeMs.takeIf { it > 0 } ?: (if (firstTokenAt > 0) finished - firstTokenAt else 0)
        val result = GenerationResult(
            model = job.model.id,
            finishReason = finish,
            content = pipeline.content.toString(),
            reasoning = pipeline.reasoning.toString(),
            toolCalls = calls.mapIndexed { index, call -> call.copy(id = "call_${job.id.takeLast(ID_TAIL)}_$index") },
            promptTokens = promptTokens,
            completionTokens = completionTokens,
            cachedTokens = reused,
            stopSequence = pipeline.stoppedBy,
            timings = JobTimings(
                queueMs = queueMs,
                loadMs = loadMs,
                prefillMs = prefillMs,
                decodeMs = decodeMs,
                firstTokenMs = if (firstTokenAt > 0) firstTokenAt - job.submittedAtMs else 0,
            ),
        )
        if (clean) {
            learn(
                ledgerKey = ledgerKey(job.model.id, job.request.client.id),
                prompt = prompt,
                rendered = text,
                messages = (if (useVerbatim) prompt.verbatimMessages else null) ?: prompt.chatInput?.messages.orEmpty(),
                raw = pipeline.rawAnswer,
                content = result.content,
                calls = result.toolCalls,
                reasoned = result.reasoning.isNotBlank(),
            )
        }
        // Recorded before the job completes, so a client holding its answer finds it counted.
        record(
            job,
            finish,
            null,
            Measured(
                prompt = result.promptTokens,
                completion = completionTokens,
                cached = reused,
                estimated = if (exact == null) aheadTokens else 0,
                loadMs = loadMs,
                prefillMs = prefillMs,
                decodeMs = decodeMs,
                decodeWallMs = if (firstTokenAt > 0) finished - firstTokenAt else 0,
                firstTokenMs = result.timings.firstTokenMs,
            ),
        )
        job.complete(JobEvent.Finished(result))
    }

    private fun runCommand(item: Item.Command) {
        var failure: Throwable? = null
        try {
            when (val action = item.action) {
                is Action.Load -> try {
                    residentFor(action.entry)
                } catch (loadFailure: RuntimeFailure) {
                    failure = loadFailure
                }
                is Action.Unload ->
                    residents.values
                        .filter { action.id == null || it.entry.id == action.id }
                        .forEach(::evict)
                is Action.Retire -> forget(action.id)
                is Action.EvictIdle -> evictIdleNow(action.force)
                Action.TrimResidents -> trimResidents()
                is Action.ForgetFailures -> {
                    broken.keys.retainAll(action.keep)
                    _status.update { it.copy(broken = broken.toMap()) }
                }
                is Action.SetFailure -> setFailure(action.id, action.reason)
            }
            publishResidents()
        } finally {
            setLane(LaneState.IDLE, running = null)
            failure?.let { item.done.completeExceptionally(it) } ?: item.done.complete(Unit)
        }
    }

    private fun evictIdleNow(force: Boolean) {
        val now = clock()
        val idleFor = config.idleUnloadMs
        residents.values.filter { force || (idleFor > 0 && now - it.lastUsedMs >= idleFor) }.forEach(::evict)
    }

    private fun setFailure(id: String, reason: String?) {
        if (reason == null) broken.remove(id) else broken[id] = reason
        _status.update { it.copy(broken = broken.toMap()) }
    }

    /** Whether [job], [writingMs] into its reply, should end it because its client is limited and another one waits. */
    private fun givesWay(job: Job, writingMs: Long): Boolean =
        job.request.client.hourlyMs != null && writingMs >= config.giveWayAfterMs && waitingClients.any { it != job.request.client.id }

    /** Unloads [id] and forgets its replies. On the lane. */
    private fun forget(id: String) {
        residents[id]?.let(::evict)
        ledgers = ledgers.filterKeys { !it.startsWith(id + "\u0000") }
    }

    /** Evicts the least recently used until [entry] fits by count and by memory. */
    private fun makeRoomFor(entry: ModelEntry) {
        val capacity = minOf(config.maxResidentModels, runtime.maxResidentModels).coerceAtLeast(1)
        while (residents.isNotEmpty() && (residents.size >= capacity || !fitsBeside(entry))) {
            evict(residents.values.minBy { it.lastUsedMs })
        }
    }

    /**
     * Whether [entry] fits in memory beside the models already there. Each passed the phone on
     * its own; two together could still take more than it has and get the app, or the apps
     * calling it, killed (codex review). Unknown needs count as not fitting: alone is safe.
     */
    private fun fitsBeside(entry: ModelEntry): Boolean {
        val budget = config.memoryBudgetBytes ?: return true
        val needs = residents.values.map { ModelMemory.needFor(it.entry) } + ModelMemory.needFor(entry)
        return needs.all { it != null } && needs.sumOf { it ?: 0 } <= budget
    }

    /** The resident session for [entry], loading it (and evicting to make room) if needed. */
    private fun residentFor(entry: ModelEntry): Resident {
        trimResidents(keep = entry.id)
        residents[entry.id]?.let {
            it.lastUsedMs = clock()
            return it
        }
        broken[entry.id]?.let { throw RuntimeFailure(it) }
        if (entry.id in retiring) throw RuntimeFailure("'${entry.id}' is being deleted.")
        runtime.unusable(entry.files)?.let {
            setFailure(entry.id, it)
            throw RuntimeFailure(it)
        }
        makeRoomFor(entry)
        setLane(LaneState.LOADING, running = current?.let { running(it, 0, 0) }, loading = entry.id)
        // Watched like a generation: a load whose native call never returns would otherwise
        // hold the lane, and every request behind it, for good (codex review).
        loadingSince = clock()
        val facts = runCatching { runtime.probe(entry.files) }.getOrElse { ModelFacts(entry.contextLength) }
        val session = try {
            runtime.open(entry.files, facts, entry.family)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: Throwable) {
            loadingSince = 0
            val reason = failure.message ?: failure::class.simpleName ?: "unknown error"
            broken[entry.id] = reason
            _status.update { it.copy(broken = broken.toMap()) }
            throw RuntimeFailure(reason, failure)
        }
        loadingSince = 0
        val window = facts.contextLength ?: entry.contextLength
        val callChars = if (facts.chunkedPrefill) {
            minOf(GENERATE_TAIL_CHARS, (facts.prefillLength ?: Int.MAX_VALUE) - 1).coerceAtLeast(1)
        } else {
            Int.MAX_VALUE
        }
        val now = clock()
        val resident = Resident(entry, session, window, callChars, now, runtime.activeThreads())
        residents[entry.id] = resident
        window?.let { knownWindows = knownWindows + (entry.id to it) }
        publishResidents()
        return resident
    }

    /** Only the lane closes sessions; pressure never frees a model during native execution. */
    private fun trimResidents(keep: String? = null) {
        val capacity = minOf(config.maxResidentModels, runtime.maxResidentModels).coerceAtLeast(1)
        var changed = false
        while (residents.size > capacity) {
            val oldest = residents.values.filter { it.entry.id != keep }.minByOrNull { it.lastUsedMs } ?: break
            evict(oldest)
            changed = true
        }
        // An already-resident request returns from residentFor immediately after this.
        // Publish now so dashboards never show an evicted model throughout that request.
        if (changed) publishResidents()
    }

    private fun evict(resident: Resident) {
        residents.remove(resident.entry.id)
        runCatching { resident.session.close() }
    }

    // ------------------------------------------------------------------------------------
    // The reaper, off the lane
    // ------------------------------------------------------------------------------------

    /** When the native load in progress began, or zero. Read by the reaper, off the lane. */
    @Volatile
    private var loadingSince = 0L

    private suspend fun reaperLoop() {
        var cancelSeenAt = 0L
        var watched: Job? = null
        var idleCheckAt = 0L
        while (true) {
            delay(REAPER_MS)
            val now = clock()
            // The lane is woken only when the queue changed: an idle server stays asleep.
            if (lock.withLock { purgeLocked(now) }) wake.trySend(Unit)

            val running = current
            if (running != null && now - running.submittedAtMs >= config.requestTimeoutMs) {
                running.cancel(FailureKind.DEADLINE)
            }
            // A cancelled job whose native call does not return is a wedged runtime, not a
            // slow one: nothing else can run until it does.
            if (running != null && running.cancelled != null) {
                if (watched !== running) {
                    watched = running
                    cancelSeenAt = now
                } else if (!wedged && now - cancelSeenAt >= config.wedgeGraceMs) {
                    wedged = true
                    _status.update { it.copy(lane = LaneState.WEDGED, admission = Admission.WEDGED) }
                    onWedged()
                }
            } else {
                watched = null
            }
            val load = loadingSince
            if (!wedged && load > 0 && now - load >= config.loadDeadlineMs) {
                wedged = true
                _status.update { it.copy(lane = LaneState.WEDGED, admission = Admission.WEDGED) }
                onWedged()
            }

            // Not while a model loads: the runtime's capacity is read under the lock a native
            // load holds, and a hung load would then hang its own watchdog (codex review).
            val quiet = running == null && loadingSince == 0L && !stopping
            if (quiet && now >= idleCheckAt) {
                idleCheckAt = now + IDLE_CHECK_MS
                val capacity = minOf(config.maxResidentModels, runtime.maxResidentModels).coerceAtLeast(1)
                if (_status.value.resident.size > capacity) {
                    scope.launch { runCatching { command(Action.TrimResidents) } }
                }
                val idleFor = config.idleUnloadMs
                val stale = idleFor > 0 && _status.value.resident.any { now - it.lastUsedMs >= idleFor }
                if (stale) scope.launch { runCatching { evictIdle(force = false) } }
            }
        }
    }

    private fun onEnvironment(env: Environment) {
        if (env.thermal >= config.cancelRunningAt) current?.cancel(FailureKind.OVERHEATED)
        val admission = when (refusalFor(env, config)) {
            null -> if (stopping) Admission.STOPPED else Admission.OPEN
            is Refusal.Paused -> if (env.thermal >= config.stopAdmittingAt) Admission.PAUSED_THERMAL else Admission.PAUSED_BATTERY
            else -> _status.value.admission
        }
        _status.update { it.copy(admission = admission) }
    }

    private fun refusalFor(env: Environment, cfg: EngineConfig): Refusal? = when {
        wedged -> Refusal.Unavailable("The runtime stopped responding; the server is restarting.")
        env.thermal >= cfg.stopAdmittingAt -> Refusal.Paused(
            "The phone is too hot to take more work (thermal ${env.thermal.name.lowercase()}).",
            THERMAL_RETRY_MS,
        )
        cfg.minBatteryPercent > 0 && !env.charging && (env.batteryPercent ?: FULL_BATTERY_PERCENT) < cfg.minBatteryPercent ->
            Refusal.Paused("The battery is below ${cfg.minBatteryPercent}% and not charging.", BATTERY_RETRY_MS)
        else -> null
    }

    // ------------------------------------------------------------------------------------
    // Bookkeeping
    // ------------------------------------------------------------------------------------

    private fun fail(job: Job, kind: FailureKind, message: String, retryAfterMs: Long? = null) {
        if (job.isComplete) return
        record(job, null, kind)
        job.complete(JobEvent.Failed(Failure(kind, message, retryAfterMs)))
    }

    /** What one finished generation measured, for its record. */
    private class Measured(
        val prompt: Int = 0,
        val completion: Int = 0,
        val cached: Int = 0,
        val estimated: Int = 0,
        val loadMs: Long = 0,
        val prefillMs: Long = 0,
        val decodeMs: Long = 0,
        val decodeWallMs: Long = 0,
        val firstTokenMs: Long = 0,
    )

    private fun record(job: Job, finish: FinishReason?, failure: FailureKind?, measured: Measured = Measured()) {
        val now = clock()
        val succeeded = finish != null
        val device = environment.value
        val entry = JobRecord(
            id = job.id,
            model = job.model.id,
            client = job.request.client.label,
            finishedAtMs = now,
            finish = finish,
            failure = failure,
            promptTokens = measured.prompt,
            completionTokens = measured.completion,
            cachedTokens = measured.cached,
            queueMs = (job.startedAtMs.takeIf { it > 0 } ?: now) - job.submittedAtMs,
            totalMs = now - job.submittedAtMs,
            loadMs = measured.loadMs,
            prefillMs = measured.prefillMs,
            decodeMs = measured.decodeMs,
            decodeWallMs = measured.decodeWallMs,
            firstTokenMs = measured.firstTokenMs,
            estimatedPromptTokens = measured.estimated,
            api = job.request.api,
            stream = job.request.stream,
            clientId = job.request.client.id,
            threads = residents[job.model.id]?.threads,
            thermal = device.thermal,
            batteryPercent = device.batteryPercent,
            charging = device.charging,
        )
        _status.update { status ->
            val totals = status.totals
            status.copy(
                recent = (listOf(entry) + status.recent).take(config.recentJobs),
                totals = totals.copy(
                    completed = totals.completed + if (succeeded) 1 else 0,
                    failed = totals.failed + if (succeeded) 0 else 1,
                    promptTokens = totals.promptTokens + measured.prompt,
                    completionTokens = totals.completionTokens + measured.completion,
                    cachedTokens = totals.cachedTokens + measured.cached,
                    prefillMs = totals.prefillMs + measured.prefillMs,
                    decodeMs = totals.decodeMs + measured.decodeMs,
                    loads = totals.loads + if (measured.loadMs > 0) 1 else 0,
                    loadMs = totals.loadMs + measured.loadMs,
                ),
            )
        }
        _records.tryEmit(entry)
    }

    private fun running(job: Job, tokens: Int, cached: Int, firstTokenAt: Long = 0) = RunningJob(
        id = job.id,
        model = job.model.id,
        client = job.request.client.label,
        clientId = job.request.client.id,
        startedAtMs = job.startedAtMs,
        generatedTokens = tokens,
        cachedTokens = cached,
        firstTokenAtMs = firstTokenAt,
    )

    private fun setLane(state: LaneState, running: RunningJob?, loading: String? = null) {
        if (wedged) return
        _status.update { it.copy(lane = state, running = running, loading = loading) }
    }

    private fun publishQueueLocked() {
        val waiting = queue.filterIsInstance<Item.Generate>()
        waitingClients = waiting.map { it.job.request.client.id }.toSet()
        _status.update { it.copy(queued = waiting.size) }
    }

    private fun publishResidents() {
        val snapshot = residents.values.map {
            ResidentInfo(it.entry.id, it.window, it.heldTokens, it.loadedAtMs, it.lastUsedMs)
        }
        _status.update { it.copy(resident = snapshot) }
    }

    private fun retryAfterMs(waiting: Int): Long = (meanJobMs * (waiting + 1)).toLong().coerceIn(MIN_RETRY_MS, MAX_RETRY_MS)

    private fun cancelMessage(kind: FailureKind): String = when (kind) {
        FailureKind.DEADLINE -> "The request ran past its deadline."
        FailureKind.CLIENT_GONE -> "The client disconnected."
        FailureKind.SLOW_CLIENT -> "The client read the stream too slowly."
        FailureKind.OVERHEATED -> "The phone overheated."
        FailureKind.SHUTTING_DOWN -> "The server is stopping."
        else -> "Cancelled."
    }

    private fun newId(): String = buildString {
        repeat(ID_LENGTH) { append(ID_ALPHABET[Random.nextInt(ID_ALPHABET.length)]) }
    }

    /** One loaded model and what its runtime is known to hold. Lane-confined. */
    private class Resident(
        val entry: ModelEntry,
        val session: LlmSession,
        val window: Int?,
        val callChars: Int,
        val loadedAtMs: Long,
        /** CPU threads the runtime reported after opening this model. */
        val threads: Int?,
    ) {
        var lastUsedMs: Long = loadedAtMs

        /** The exact text the runtime holds since its last reset, or empty when unknown. */
        var fedText: String = ""

        /** The client whose conversation [fedText] is; only it may extend the cache. */
        var owner: String? = null

        /** Occupied positions, estimated; kept even when [fedText] is unknown. */
        var heldTokens: Int = 0

        /** Whether the runtime has consumed anything since its last reset. */
        var dirty: Boolean = false
    }

    private companion object {
        /** Reply ledgers kept at once, across models and keys. */
        const val MAX_LEDGERS = 32
        const val GENEROUS_CHARS_PER_TOKEN = 6
        const val POLL_MS = 50L
        const val REAPER_MS = 250L
        const val PROGRESS_MS = 250L
        const val IDLE_CHECK_MS = 30_000L
        const val THERMAL_RETRY_MS = 60_000L
        const val BATTERY_RETRY_MS = 300_000L
        const val MIN_RETRY_MS = 1_000L
        const val SECONDS_PER_MINUTE = 60L

        /** What an unknown battery level counts as: never the reason to refuse work. */
        const val FULL_BATTERY_PERCENT = 100
        const val MAX_RETRY_MS = 120_000L
        const val RECORD_BUFFER = 64

        /** A client id no key has, so a rendering never picks up anyone's ledger. */
        const val RENDER_ONLY = "\u0000render"
        const val EWMA = 0.2
        const val ID_LENGTH = 24
        const val ID_TAIL = 8
        const val ID_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
        const val LEDGER_SIZE = 16
        const val MAX_OPENER_CHARS = 64
        const val PROBE = "\u0001execuserve-probe\u0001"
    }
}

/**
 * About how many tokens [request]'s prompt is, rendered as it would be run: an estimate, and
 * whatever its length, since a count is how a client learns that it is too long.
 */
fun Engine.estimatePromptTokens(request: GenerationRequest): Int = (render(request, checkWindow = false).length + CHARS_PER_TOKEN - 1) / CHARS_PER_TOKEN
