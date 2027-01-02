package org.experimentalmachines.execuserve.server

import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.ApplicationCallPipeline
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.http.HttpRequestLifecycle
import io.ktor.server.plugins.cors.routing.CORS
import io.ktor.server.request.receiveChannel
import io.ktor.server.response.header
import io.ktor.server.response.respondBytesWriter
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.route
import io.ktor.server.routing.routing
import io.ktor.utils.io.ByteWriteChannel
import io.ktor.utils.io.readBuffer
import io.ktor.utils.io.writeStringUtf8
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.ChannelResult
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.selects.onTimeout
import kotlinx.coroutines.selects.selectUnbiased
import kotlinx.io.readByteArray
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.put
import org.experimentalmachines.execuserve.api.ApiError
import org.experimentalmachines.execuserve.api.ApiJson
import org.experimentalmachines.execuserve.api.ChatCompletionRequest
import org.experimentalmachines.execuserve.api.ChatResponses
import org.experimentalmachines.execuserve.api.CompletionRequest
import org.experimentalmachines.execuserve.api.CompletionResponses
import org.experimentalmachines.execuserve.api.HttpStatus
import org.experimentalmachines.execuserve.api.MessageObjects
import org.experimentalmachines.execuserve.api.ModelOut
import org.experimentalmachines.execuserve.api.ModelResponses
import org.experimentalmachines.execuserve.api.ReplyOut
import org.experimentalmachines.execuserve.api.Sse
import org.experimentalmachines.execuserve.api.Timings
import org.experimentalmachines.execuserve.api.Usage
import org.experimentalmachines.execuserve.engine.ClientId
import org.experimentalmachines.execuserve.engine.Engine
import org.experimentalmachines.execuserve.engine.FailureKind
import org.experimentalmachines.execuserve.engine.GenerationRequest
import org.experimentalmachines.execuserve.engine.GenerationResult
import org.experimentalmachines.execuserve.engine.Job
import org.experimentalmachines.execuserve.engine.JobEvent
import org.experimentalmachines.execuserve.engine.JobRecord
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.Refusal
import org.experimentalmachines.execuserve.engine.RuntimeFailure
import org.experimentalmachines.execuserve.engine.Units

/** Everything the routes need, supplied by whichever platform hosts the server. */
// One field per thing a route reads; the defaulted ones are for hosts that keep their own.
@Suppress("LongParameterList")
class ServerContext(
    val engine: Engine,
    val settings: ServerSettings,
    val keys: KeyVerifier,
    /** This device's current addresses and names, for the `Host` check. */
    val deviceHosts: () -> Set<String>,
    val version: String,
    val nowSeconds: () -> Long,
    /** CPU threads the runtime computes with, when known. */
    val threads: () -> Int? = { null },
    /** The run history, newest first; empty where none is kept (the dev server). */
    val runs: () -> List<JobRecord> = { emptyList() },
    /** Responses kept for `previous_response_id`. */
    val conversations: Conversations = Conversations(clock = { nowSeconds() * Units.MS_PER_SECOND }),
    /** Browsers waiting to sign in by the phone's camera; the host keeps one across restarts. */
    val pairings: Pairings = Pairings(clock = { nowSeconds() * Units.MS_PER_SECOND }),
)

/** The whole HTTP surface. See ARCHITECTURE.md, "HTTP API". */
fun Application.execuServe(ctx: ServerContext) {
    // A client that hangs up cancels its handler at once, and the handler cancels its job:
    // without this, CIO said nothing until a write failed, so a client that left during a
    // long prompt kept the lane reading it for nobody (37 s on the POCO, 2026-09-30).
    // shortcut: not for a request with `Connection: close` or HTTP/1.0. CIO stops reading such a
    // connection (`isLastHttpRequest` in its ServerPipeline.kt, Ktor 3.6.0 to 3.6.3 and main), so
    // its client's leaving shows only at a write, and without streaming not at all. Remove this
    // note when Ktor reads on.
    install(HttpRequestLifecycle) { cancelCallOnClose = true }
    if (ctx.settings.corsOrigins.isNotEmpty()) {
        install(CORS) {
            ctx.settings.corsOrigins.forEach { origin ->
                val scheme = origin.substringBefore("://", "http")
                allowHost(origin.substringAfter("://"), schemes = listOf(scheme))
            }
            allowHeader(HttpHeaders.Authorization)
            allowHeader(HttpHeaders.ContentType)
            // Anthropic's clients authenticate and version with headers of their own.
            allowHeader("x-api-key")
            allowHeader("anthropic-version")
            allowHeader("anthropic-beta")
            allowHeader("anthropic-dangerous-direct-browser-access")
            // OpenAI's SDKs send these when configured with an organization or project.
            allowHeader("OpenAI-Organization")
            allowHeader("OpenAI-Project")
            // The official JavaScript SDKs describe themselves in X-Stainless-* headers.
            allowHeaders { it.startsWith("x-stainless-", ignoreCase = true) }
            exposeHeader("x-execuserve-ignored")
            exposeHeader(HttpHeaders.RetryAfter)
            exposeHeader(SHOULD_RETRY)
            allowMethod(HttpMethod.Get)
            allowMethod(HttpMethod.Post)
        }
    }

    intercept(ApplicationCallPipeline.Plugins) {
        if (!Hosts.allowed(call.request.headers[HttpHeaders.Host], ctx.deviceHosts(), ctx.settings)) {
            call.respondError(
                ApiError(
                    HttpStatus.FORBIDDEN,
                    "invalid_request_error",
                    "The Host header does not name this server. Add the name in ExecuServe's settings if it is yours.",
                    "host_not_allowed",
                ),
            )
            finish()
        }
    }

    routing {
        webChat()
        pairingRoutes(ctx)
        get("/health") {
            val stopping = ctx.engine.status.value.admission.name == "STOPPED"
            call.respondText(
                if (stopping) """{"status":"stopping"}""" else """{"status":"ok"}""",
                ContentType.Application.Json,
                if (stopping) HttpStatusCode.ServiceUnavailable else HttpStatusCode.OK,
            )
        }
        apiRoutes(ctx)
        telemetry(ctx)
        route("/models/{hostedModel}") {
            modelChat(ctx)
            apiRoutes(ctx)
        }
        // Anything else: a JSON error in the caller's protocol, not an empty 404 a client SDK
        // cannot read. The wildcard ranks below every real route.
        route("{unknown...}") {
            handle { call.handle { throw ApiError.notFound(request.local.uri.substringBefore('?')) } }
        }
    }
}

/** Both mounts use one engine, key identity, queue and resource policy. */
private fun Route.apiRoutes(ctx: ServerContext) {
    get("/v1/models") {
        call.handle {
            client(ctx)
            val models = hostedModels(ctx)
            // Anthropic's SDKs read their own model objects (type, display_name, created_at)
            // and page markers; everyone else gets OpenAI's list.
            respondJson(if (speaksAnthropic()) anthropicModels(models) else ModelResponses.list(models.map { modelOut(ctx, it) }))
        }
    }
    get("/v1/models/{id...}") {
        call.handle {
            client(ctx)
            val name = routeParameters.getAll("id").orEmpty().joinToString("/")
            val entry = resolveModel(ctx, name, fromBody = false)
            respondJson(if (speaksAnthropic()) anthropicModel(entry) else modelOut(ctx, entry).toJson())
        }
    }
    post("/v1/chat/completions") { call.handle { chat(ctx) } }
    post("/v1/completions") { call.handle { completion(ctx) } }
    post("/v1/responses") { call.handle { responses(ctx) } }
    // Not wrapped in handle: the Messages API answers its errors in Anthropic's shape.
    post("/v1/messages") { call.messages(ctx) }
    post("/v1/messages/count_tokens") { call.countTokens(ctx) }
    post("/apply-template") { call.handle { applyTemplate(ctx) } }
    get("/v1/execuserve/status") {
        call.handle {
            val caller = client(ctx)
            // A key sees its own recent requests, not what other clients asked.
            respondJson(statusBody(ctx, caller))
        }
    }
    post("/v1/execuserve/models/{id}/load") {
        call.handle {
            val caller = client(ctx)
            requireLoadUnload()
            val id = resolveModel(ctx, routeParameters["id"].orEmpty(), fromBody = false).id
            try {
                ctx.engine.load(id)
            } catch (failure: RuntimeFailure) {
                throw ApiError(HttpStatus.INTERNAL_SERVER_ERROR, "server_error", failure.message ?: "The model could not be loaded.", "model_load_failed")
            }
            respondJson(statusBody(ctx, caller))
        }
    }
    post("/v1/execuserve/models/{id}/unload") {
        call.handle {
            val caller = client(ctx)
            requireLoadUnload()
            ctx.engine.unload(resolveModel(ctx, routeParameters["id"].orEmpty(), fromBody = false).id)
            respondJson(statusBody(ctx, caller))
        }
    }
}

// ----------------------------------------------------------------------------------------
// Handlers
// ----------------------------------------------------------------------------------------

private suspend fun ApplicationCall.chat(ctx: ServerContext) {
    val client = client(ctx)
    requireChat()
    ctx.engine.requireTime(client)
    val tree = readObject(ctx.settings.maxBodyBytes)
    // The legacy function-calling fields would decode to nothing and the reply would ignore
    // them: refused, with the field that replaced them.
    listOf("functions", "function_call").firstOrNull { it in tree && tree[it] !is JsonNull }?.let { legacy ->
        throw ApiError.unsupported(legacy, "Legacy function calling is not supported. Send the functions as tools (and function_call as tool_choice).")
    }
    val request = decode<ChatCompletionRequest>(tree)
    val entry = resolveModel(ctx, request.model)
    val generation = Translate.chat(request, client, ctx.engine.templateFor(entry))
    markIgnored(tree, Translate.droppedTools(request) + strictTools(tree))
    val jobs = submitAll(ctx, listOf(generation), request.n)
    val head = Head("chatcmpl-${jobs[0].id}", ctx.nowSeconds(), jobs[0].model.id)
    if (request.stream) {
        val usage = SharedUsage(jobs.size, request.n ?: 1, request.streamOptions?.includeUsage == true)
        stream(jobs.mapIndexed { index, job -> Reply(job, ChatStream(head, index, usage)) })
    } else {
        val results = drainAll(jobs)
        val replies = results.map { ReplyOut(it.content, it.finishReason.wire, it.reasoning, it.toolCalls.map(::toolCallOut)) }
        respondJson(ChatResponses.completion(head.id, head.created, head.model, replies, usageOf(results, request.n ?: 1), timingsOf(results)))
    }
}

/**
 * `POST /apply-template`, llama.cpp's name for it: a Chat Completions body in, the exact
 * prompt text the model would read out. There is no tokenizer on this side of the runtime,
 * so the length is given in characters and no token count is claimed.
 */
private suspend fun ApplicationCall.applyTemplate(ctx: ServerContext) {
    val client = client(ctx)
    requireChat()
    val tree = readObject(ctx.settings.maxBodyBytes)
    val request = decode<ChatCompletionRequest>(tree)
    val entry = resolveModel(ctx, request.model)
    val prompt = try {
        // Rendered for the model resolved, which on a model's endpoint may not be the body's name.
        ctx.engine.render(Translate.chat(request.copy(model = entry.id), client, ctx.engine.templateFor(entry)))
    } catch (refusal: Refusal) {
        throw refusalError(refusal)
    }
    respondJson(
        buildJsonObject {
            put("model", entry.id)
            put("prompt", prompt)
            put("characters", prompt.length)
        },
    )
}

private suspend fun ApplicationCall.completion(ctx: ServerContext) {
    val client = client(ctx)
    requireChat()
    ctx.engine.requireTime(client)
    val tree = readObject(ctx.settings.maxBodyBytes)
    val request = decode<CompletionRequest>(tree)
    val generations = Translate.completion(request, client)
    markIgnored(tree)
    val jobs = submitAll(ctx, generations, request.n)
    val head = Head("cmpl-${jobs[0].id}", ctx.nowSeconds(), jobs[0].model.id)
    if (request.stream) {
        val usage = SharedUsage(jobs.size, request.n ?: 1, request.streamOptions?.includeUsage == true)
        stream(jobs.mapIndexed { index, job -> Reply(job, CompletionStream(head, index, usage)) })
    } else {
        val results = drainAll(jobs)
        val replies = results.map { ReplyOut(it.content, it.finishReason.wire) }
        respondJson(CompletionResponses.completion(head.id, head.created, head.model, replies, usageOf(results, request.n ?: 1), timingsOf(results)))
    }
}

/**
 * A job for each reply asked for, [n] to each of [prompts], in that order. They are ordinary
 * requests of this client from here on: they share the pages of their prompt and the steps,
 * and count one by one against its limits. All are taken or, when one is refused, none.
 */
private suspend fun ApplicationCall.submitAll(ctx: ServerContext, prompts: List<GenerationRequest>, n: Int?): List<Job> {
    val each = n ?: 1
    if (each < 1) throw ApiError.badRequest("n must be at least 1", "n")
    val most = ctx.engine.config.maxPerClient
    if (each.toLong() * prompts.size > most) {
        throw ApiError.badRequest("A client can have $most replies written at once, and this asks for more.", if (each > 1) "n" else "prompt")
    }
    val jobs = mutableListOf<Job>()
    try {
        // One reading of the prompt to report on, however many replies.
        for (prompt in prompts) repeat(each) { jobs += submit(ctx, if (jobs.isEmpty()) prompt else prompt.copy(reportProgress = false)) }
        return jobs
    } catch (refused: Throwable) {
        jobs.forEach { it.cancel() }
        throw refused
    }
}

/** What all of [jobs] ended with; the first that fails ends the others. */
private suspend fun drainAll(jobs: List<Job>): List<GenerationResult> = try {
    coroutineScope {
        jobs.map { job ->
            async {
                when (val end = drain(job)) {
                    is JobEvent.Finished -> end.result
                    is JobEvent.Failed -> throw failureError(end.failure)
                    else -> throw ApiError.internal("The job ended without a result.")
                }
            }
        }.awaitAll()
    }
} finally {
    jobs.cancelOpen()
}

internal suspend fun ApplicationCall.submit(ctx: ServerContext, request: GenerationRequest): Job = try {
    // Submitted under the resolved id: on a model's endpoint the name asked for may be any.
    ctx.engine.submit(request.copy(model = resolveModel(ctx, request.model).id))
} catch (refusal: Refusal) {
    throw refusalError(refusal)
}

/** Waits for a non-streaming job; a handler cancelled meanwhile cancels the job. */
internal suspend fun drain(job: Job): JobEvent {
    try {
        for (event in job.stream) Unit
        return job.outcome.await()
    } finally {
        if (!job.outcome.isCompleted) job.cancel(FailureKind.CLIENT_GONE)
    }
}

// ----------------------------------------------------------------------------------------
// Streaming
// ----------------------------------------------------------------------------------------

/**
 * How one kind of response turns job events into server-sent events, already framed: Chat
 * Completions sends bare `data:` lines ending in `[DONE]`, the Responses API sends named,
 * typed events and no terminator.
 */
internal interface StreamFormat {
    fun opening(): List<String>
    fun delta(delta: JobEvent.Delta): List<String>
    fun finish(result: GenerationResult): List<String>
    fun failure(error: ApiError): List<String>
    fun done(): List<String>

    /** Prompt-reading progress, for formats that carry it; none by default. */
    fun progress(progress: JobEvent.Progress): List<String> = emptyList()

    /** What an idle gap sends: an SSE comment, unless the protocol names its own (Anthropic's `ping`). */
    fun heartbeat(): String = Sse.comment("working")
}

/** One of the replies a request is answered with, and how it is written. */
internal class Reply(val job: Job, val format: StreamFormat)

internal suspend fun ApplicationCall.stream(job: Job, format: StreamFormat, beforeFinish: suspend (GenerationResult) -> Unit = {}) =
    stream(listOf(Reply(job, format)), beforeFinish)

/**
 * Streams [replies] as server-sent events, each as it is written.
 *
 * Nothing is written until the first token (or [COMMIT_AFTER_MS] of silence), so a job
 * that fails on the way there (a queue timeout, a model that will not load, a prompt the
 * window cannot hold) still answers with a real status, which is what the OpenAI SDKs
 * retry on. After that a failure can only travel in-stream, as an `error` object the
 * Python SDK raises, and ends the stream. One coroutine does all the writing, heartbeats
 * included.
 */
internal suspend fun ApplicationCall.stream(replies: List<Reply>, beforeFinish: suspend (GenerationResult) -> Unit = {}) {
    val jobs = replies.map { it.job }
    try {
        // Progress was asked for, so it opens the stream: a client that wants it has
        // traded an early failure's HTTP status for seeing the prompt being read.
        var next = nextOf(replies, COMMIT_AFTER_MS)
        while (next?.second is JobEvent.Started) next = nextOf(replies, COMMIT_AFTER_MS)
        (next?.second as? JobEvent.Failed)?.let { throw failureError(it.failure) }

        response.header(HttpHeaders.CacheControl, "no-cache")
        response.header("X-Accel-Buffering", "no")
        val written = CompletableDeferred<Unit>()
        respondBytesWriter(contentType = ContentType.Text.EventStream) {
            try {
                write(replies, next, beforeFinish)
            } catch (gone: Throwable) {
                // A write to a closed socket is how a disconnect shows itself.
                jobs.cancelOpen()
                throw gone
            } finally {
                written.complete(Unit)
            }
        }
        // Some engines schedule the body writer and return immediately from respond().
        // Keep this handler alive until it finishes; otherwise our cleanup mistakes that
        // handoff for a disconnect and cancels a healthy request during prompt evaluation.
        // A real disconnect still cancels this await and reaches the cleanup below.
        written.await()
    } finally {
        jobs.cancelOpen()
    }
}

/** Everything from the opening to the terminator; [first] was received before the stream began. */
private suspend fun ByteWriteChannel.write(replies: List<Reply>, first: Pair<Reply, JobEvent>?, beforeFinish: suspend (GenerationResult) -> Unit) {
    replies.forEach { reply -> reply.format.opening().forEach { send(it) } }
    val open = replies.toMutableList()
    var next = first ?: nextOf(open, HEARTBEAT_MS)
    while (open.isNotEmpty()) {
        next?.let { (reply, event) ->
            // Before the terminal event: a client acting on it at once must find whatever it
            // announces already done.
            if (event is JobEvent.Finished) beforeFinish(event.result)
            // Before the error is written, which a client that does not read can hold up.
            if (event is JobEvent.Failed) replies.map { it.job }.cancelOpen()
            reply.format.lines(event).forEach { send(it) }
            if (event is JobEvent.Finished) open -= reply
            if (event is JobEvent.Failed) open.clear()
        }
        if (next == null) send(replies.first().format.heartbeat())
        if (open.isNotEmpty()) next = nextOf(open, HEARTBEAT_MS)
    }
    replies.first().format.done().forEach { send(it) }
}

private fun List<Job>.cancelOpen() = forEach { if (!it.outcome.isCompleted) it.cancel(FailureKind.CLIENT_GONE) }

/** What [event] adds to a stream in this format; events a format does not carry add nothing. */
private fun StreamFormat.lines(event: JobEvent): List<String> = when (event) {
    is JobEvent.Delta -> delta(event)
    is JobEvent.Progress -> progress(event)
    is JobEvent.Finished -> finish(event.result)
    is JobEvent.Failed -> failure(failureError(event.failure))
    is JobEvent.Started -> emptyList()
}

/**
 * The next event of any of [replies], its outcome once there are no more, or null after
 * [timeoutMs]. A select rather than a timeout around `receive`, because a receive cancelled
 * by its timeout can drop an element it had already taken off the channel, and a dropped
 * element is a missing piece of someone's reply. Unbiased, or the first of several replies
 * would keep a slow reader from the others.
 */
@OptIn(ExperimentalCoroutinesApi::class)
private suspend fun nextOf(replies: List<Reply>, timeoutMs: Long): Pair<Reply, JobEvent>? {
    val (reply, event) = selectUnbiased<Pair<Reply, ChannelResult<JobEvent>>?> {
        replies.forEach { reply -> reply.job.stream.onReceiveCatching { reply to it } }
        onTimeout(timeoutMs) { null }
    } ?: return null
    return reply to (event.getOrNull() ?: reply.job.outcome.await())
}

private suspend fun ByteWriteChannel.send(text: String) {
    writeStringUtf8(text)
    flush()
}

/** Chat Completions and legacy Completions: bare `data:` chunks, then `[DONE]`. */
private abstract class DataStream : StreamFormat {
    abstract fun openingChunks(): List<JsonObject>
    abstract fun deltaChunks(delta: JobEvent.Delta): List<JsonObject>
    abstract fun finishChunks(result: GenerationResult): List<JsonObject>

    /** After the last reply of the request. */
    abstract fun lastChunks(): List<JsonObject>

    override fun opening() = openingChunks().map(Sse::data)
    override fun delta(delta: JobEvent.Delta) = deltaChunks(delta).map(Sse::data)
    override fun finish(result: GenerationResult) = finishChunks(result).map(Sse::data)
    override fun failure(error: ApiError) = listOf(Sse.data(error.toJson()))
    override fun done() = lastChunks().map(Sse::data) + Sse.DONE
}

/** What every chunk of a response says of it. */
private class Head(val id: String, val created: Long, val model: String)

/** What the replies to one request cost together, once the last of them is done. */
private class SharedUsage(replies: Int, private val n: Int, private val wanted: Boolean) {
    private val results = arrayOfNulls<GenerationResult>(replies)

    fun finished(index: Int, result: GenerationResult) {
        results[index] = result
    }

    /** Nothing when nobody asked, or when a reply failed. */
    fun chunk(write: (Usage, Timings?) -> JsonObject): List<JsonObject> {
        val all = results.filterNotNull()
        return if (wanted && all.size == results.size) listOf(write(usageOf(all, n), timingsOf(all))) else emptyList()
    }
}

private class ChatStream(private val head: Head, private val index: Int, private val usage: SharedUsage) : DataStream() {
    override fun progress(progress: JobEvent.Progress) = with(progress) {
        listOf(Sse.data(ChatResponses.progressChunk(head.id, head.created, head.model, processedChars, totalChars, cachedTokens, elapsedMs)))
    }

    private fun chunk(delta: JsonObject, finishReason: String? = null) = ChatResponses.chunk(head.id, head.created, head.model, delta, finishReason, index)

    override fun openingChunks() = listOf(chunk(ChatResponses.roleDelta()))

    override fun deltaChunks(delta: JobEvent.Delta): List<JsonObject> = buildList {
        if (delta.reasoning.isNotEmpty()) add(chunk(ChatResponses.reasoningDelta(delta.reasoning)))
        if (delta.content.isNotEmpty()) add(chunk(ChatResponses.contentDelta(delta.content)))
    }

    override fun finishChunks(result: GenerationResult): List<JsonObject> = buildList {
        usage.finished(index, result)
        if (result.toolCalls.isNotEmpty()) add(chunk(ChatResponses.toolCallsDelta(result.toolCalls.map(::toolCallOut))))
        add(chunk(ChatResponses.emptyDelta(), result.finishReason.wire))
    }

    override fun lastChunks() = usage.chunk { all, timings -> ChatResponses.usageChunk(head.id, head.created, head.model, all, timings) }
}

private class CompletionStream(private val head: Head, private val index: Int, private val usage: SharedUsage) : DataStream() {
    private fun chunk(text: String, finishReason: String?) = CompletionResponses.chunk(head.id, head.created, head.model, text, finishReason, index)

    override fun openingChunks() = emptyList<JsonObject>()

    override fun deltaChunks(delta: JobEvent.Delta): List<JsonObject> = if (delta.content.isEmpty()) emptyList() else listOf(chunk(delta.content, null))

    override fun finishChunks(result: GenerationResult): List<JsonObject> {
        usage.finished(index, result)
        return listOf(chunk("", result.finishReason.wire))
    }

    override fun lastChunks() = usage.chunk { all, _ -> CompletionResponses.usageChunk(head.id, head.created, head.model, all) }
}

// ----------------------------------------------------------------------------------------
// Plumbing
// ----------------------------------------------------------------------------------------

/**
 * Who is calling, with what its key may do ([permissions]). A presented key must be valid,
 * whatever the address; no key is accepted only from loopback, only when the user opened
 * loopback, and then only to chat.
 */
internal fun ApplicationCall.client(ctx: ServerContext): ClientId {
    // Anthropic's SDKs send the key as x-api-key on every route, /v1/models included.
    request.headers[API_KEY_HEADER]?.let { presented ->
        return admit(ctx.keys.verify(presented.trim()) ?: throw ApiError.unauthorized())
    }
    val header = request.headers[HttpHeaders.Authorization]
    if (header != null) {
        val token = header.takeIf { it.startsWith("Bearer ", ignoreCase = true) }?.substring(BEARER.length)?.trim()
            ?: throw ApiError.unauthorized()
        return admit(ctx.keys.verify(token) ?: throw ApiError.unauthorized())
    }
    if (ctx.settings.openLoopback && isLoopbackPeer(request.local.remoteAddress)) {
        grant(KeyPermissions.CHAT)
        return ClientId("loopback", "local app")
    }
    throw ApiError.unauthorized()
}

private fun ApplicationCall.admit(key: ApiKey): ClientId {
    grant(key.permissions)
    return key.client
}

/** Read by OpenAI's and Anthropic's SDKs ahead of their own retry rules. */
private const val SHOULD_RETRY = "x-should-retry"

/** Anthropic's header for the API key. */
internal const val API_KEY_HEADER = "x-api-key"

internal fun isLoopbackPeer(address: String): Boolean {
    val a = address.lowercase().removePrefix("/")
    return a.startsWith("127.") || a == "::1" || a == "0:0:0:0:0:0:0:1" || a.startsWith("::ffff:127.") || a == "localhost"
}

internal suspend fun ApplicationCall.readObject(limit: Long): JsonObject {
    request.headers[HttpHeaders.ContentLength]?.toLongOrNull()?.let { if (it > limit) throw ApiError.tooLarge(limit) }
    // Read one byte past the limit so a chunked body that exceeds it is caught while
    // reading, not trusted on its word.
    val bytes = receiveChannel().readBuffer(limit + 1).readByteArray()
    if (bytes.size > limit) throw ApiError.tooLarge(limit)
    val element: JsonElement = try {
        ApiJson.parseToJsonElement(bytes.decodeToString())
    } catch (bad: SerializationException) {
        throw ApiError.badRequest("The body is not valid JSON: ${bad.message?.lineSequence()?.firstOrNull()}")
    }
    return element as? JsonObject ?: throw ApiError.badRequest("The body must be a JSON object")
}

internal inline fun <reified T> decode(tree: JsonObject): T = try {
    ApiJson.decodeFromJsonElement<T>(tree)
} catch (bad: SerializationException) {
    throw ApiError.badRequest("Malformed request: ${bad.message?.lineSequence()?.firstOrNull()}")
} catch (bad: IllegalArgumentException) {
    throw ApiError.badRequest("Malformed request: ${bad.message?.lineSequence()?.firstOrNull()}")
}

internal fun ApplicationCall.markIgnored(tree: JsonObject, more: List<String> = emptyList()) {
    val ignored = Translate.ignoredIn(tree) + more
    if (ignored.isNotEmpty()) response.header("x-execuserve-ignored", ignored.joinToString(", "))
}

internal suspend fun ApplicationCall.respondJson(json: JsonElement, status: HttpStatusCode = HttpStatusCode.OK) =
    respondText(json.toString(), ContentType.Application.Json, status)

/** When to come back, and whether an SDK should do so by itself. */
internal fun ApplicationCall.retryHeaders(error: ApiError) {
    error.retryAfterSeconds?.let { response.header(HttpHeaders.RetryAfter, it.toString()) }
    if (!error.shouldRetry) response.header(SHOULD_RETRY, "false")
}

private suspend fun ApplicationCall.respondError(error: ApiError) {
    retryHeaders(error)
    // An Anthropic client reads Anthropic's shape, wherever the error comes from.
    val body = if (speaksAnthropic()) MessageObjects.error(error) else error.toJson()
    respondJson(body, HttpStatusCode.fromValue(error.status))
}

/** Whether the caller is an Anthropic client: its version header, or the Messages route. */
internal fun ApplicationCall.speaksAnthropic(): Boolean =
    request.headers["anthropic-version"] != null || request.local.uri.substringBefore('?').contains("/v1/messages")

/**
 * A person who opened an API address in a browser (the base URL, or `/v1/models`) is sent to
 * the chat page, which asks for the key, rather than shown a 401 or 404 in JSON. Only page
 * loads that carry no credential: an SDK asks for JSON, and a request with a key wants its
 * error. The target is this server's own path, never one taken from the request.
 */
private suspend fun ApplicationCall.pageInstead(error: ApiError): Boolean {
    val path = request.local.uri.substringBefore('?')
    val page = request.local.method == HttpMethod.Get &&
        error.status in setOf(HttpStatus.UNAUTHORIZED, HttpStatus.NOT_FOUND) &&
        request.headers[HttpHeaders.Accept].orEmpty().contains("text/html") &&
        request.headers[HttpHeaders.Authorization] == null &&
        request.headers["x-api-key"] == null
    if (!page) return false
    // A model's own API sends to that model's page; everything else to the root.
    val mount = MODEL_MOUNT.find(path)?.value
    val target = if (mount != null && path.startsWith(mount + "v1")) mount else "/"
    if (target == path) return false
    response.header(HttpHeaders.Location, target)
    response.header("Cache-Control", "no-store")
    respondText("", status = HttpStatusCode.Found)
    return true
}

private val MODEL_MOUNT = Regex("^/models/[^/]+/")

/** Runs a handler and turns anything it throws into OpenAI's error shape. */
internal suspend fun ApplicationCall.handle(block: suspend ApplicationCall.() -> Unit) {
    try {
        block()
    } catch (error: ApiError) {
        if (!pageInstead(error)) respondError(error)
    } catch (refusal: Refusal) {
        respondError(refusalError(refusal))
    } catch (malformed: IllegalArgumentException) {
        // A field of the wrong JSON kind deep in a body ({"type": {}} where a string belongs)
        // surfaces from the JSON accessors: the client's mistake, said as a 400, not a 500.
        if (malformed.message.orEmpty().contains("is not a Json")) {
            runCatching { respondError(ApiError.badRequest("A field in the body has the wrong JSON type: ${malformed.message}")) }
        } else {
            runCatching { respondError(ApiError.internal(malformed.message ?: "error")) }
        }
    } catch (cancelled: kotlinx.coroutines.CancellationException) {
        throw cancelled
    } catch (failure: Throwable) {
        // After a stream has started the response is committed and this cannot be sent;
        // Ktor then just closes the connection, which is the only thing left to do.
        runCatching { respondError(ApiError.internal(failure.message ?: failure::class.simpleName ?: "error")) }
    }
}

private fun modelOut(ctx: ServerContext, entry: ModelEntry): ModelOut {
    val resident = ctx.engine.status.value.resident.firstOrNull { it.id == entry.id }
    val template = ctx.engine.templateFor(entry)
    return ModelOut(
        id = entry.id,
        created = entry.installedAtMs / Units.MS_PER_SECOND,
        contextLength = entry.contextLength ?: resident?.contextLength,
        loaded = resident != null,
        family = entry.family,
        sizeBytes = entry.sizeBytes,
        // The delegate the file was exported for, not only the runtime: one ExecuTorch runtime
        // opens both CPU and GPU exports. Catalog installs record it; a file copied in by hand
        // has only its name to go on (codex QA).
        backend = when (entry.backend ?: if ("vulkan" in entry.id.lowercase()) "vulkan" else null) {
            "vulkan" -> "executorch-vulkan"
            "qnn" -> "executorch-qnn"
            "mtk" -> "executorch-neuropilot"
            else -> ctx.engine.runtimeId
        },
        // Only the aliases that pick this model: one another installed build also claims
        // resolves to neither, and listing it would promise a name that answers 404.
        aliases = entry.aliases.filter { ctx.engine.resolve(it)?.id == entry.id }.sorted(),
        ownedBy = entry.lab ?: "execuserve",
        capabilities = buildList {
            add("completions")
            if (template != null) {
                add("chat")
                if (template.supportsTools) add("tools")
                if (template.supportsThinking) add("reasoning")
            }
        },
    )
}

private const val BEARER = "Bearer "
private const val COMMIT_AFTER_MS = 15_000L
private const val HEARTBEAT_MS = 5_000L

/** `strict` on a function tool promises its schema, which nothing here enforces: named as ignored. */
internal fun strictTools(tree: JsonObject): List<String> =
    if ((tree["tools"] as? JsonArray).orEmpty().any { tool -> ((tool as? JsonObject)?.get("function") as? JsonObject)?.get("strict")?.toString() == "true" }) {
        listOf("tools[].function.strict")
    } else {
        emptyList()
    }

/** A model as Anthropic's Models API describes one. */
@OptIn(kotlin.time.ExperimentalTime::class)
private fun anthropicModel(entry: ModelEntry): JsonObject = buildJsonObject {
    put("type", "model")
    put("id", entry.id)
    put("display_name", entry.id)
    put("created_at", kotlin.time.Instant.fromEpochMilliseconds(entry.installedAtMs.coerceAtLeast(0)).toString())
}

/** Every model in one page, as Anthropic's list pages them. */
private fun anthropicModels(models: List<ModelEntry>): JsonObject = buildJsonObject {
    put("data", JsonArray(models.map(::anthropicModel)))
    put("has_more", false)
    put("first_id", models.firstOrNull()?.id?.let(::JsonPrimitive) ?: JsonNull)
    put("last_id", models.lastOrNull()?.id?.let(::JsonPrimitive) ?: JsonNull)
}
