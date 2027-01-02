package org.experimentalmachines.execuserve.server

import io.ktor.client.plugins.defaultRequest
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.experimentalmachines.execuserve.engine.Engine
import org.experimentalmachines.execuserve.engine.EngineConfig
import org.experimentalmachines.execuserve.engine.LlmRuntime
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.ModelFiles
import org.experimentalmachines.execuserve.engine.StaticModelSource
import org.experimentalmachines.execuserve.testing.FakeRuntime
import org.experimentalmachines.execuserve.testing.FakeSharedRuntime
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** One request that asks for several replies: `n` above 1, or several prompts. */
class SeveralRepliesTest {

    private val laneExecutor = Executors.newSingleThreadExecutor()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @AfterTest
    fun tearDown() {
        scope.cancel()
        laneExecutor.shutdownNow()
    }

    private fun serve(
        runtime: LlmRuntime,
        config: EngineConfig = EngineConfig(),
        window: Int = 4096,
        block: suspend (post: suspend (path: String, body: String) -> HttpResponse, status: suspend () -> JsonObject) -> Unit,
    ) = testApplication {
        val models = listOf(ModelEntry("m", ModelFiles("/m/q.pte", "/m/q.json"), "qwen3", 1, window))
        val engine = Engine(runtime, StaticModelSource(models), laneExecutor.asCoroutineDispatcher(), scope, config)
        engine.start()
        val keys = StaticKeys(listOf(ApiKey("k1", "test", "sk-test")))
        application { execuServe(ServerContext(engine, ServerSettings(), keys, { emptySet() }, "test", { 1 })) }
        val http = createClient {
            defaultRequest {
                if (HttpHeaders.Host !in headers) headers.append(HttpHeaders.Host, "localhost:8080")
                header(HttpHeaders.Authorization, "Bearer sk-test")
            }
        }
        block(
            { path, body ->
                http.post(path) {
                    contentType(ContentType.Application.Json)
                    setBody(body)
                }
            },
            { json(http.get("/v1/execuserve/status").bodyAsText()) },
        )
    }

    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private fun JsonObject.text(key: String) = getValue(key).jsonPrimitive.content
    private fun JsonObject.number(key: String) = getValue(key).jsonPrimitive.int
    private fun JsonObject.list(key: String) = getValue(key).jsonArray.map { it.jsonObject }
    private fun JsonObject.part(key: String) = getValue(key).jsonObject
    private fun chunks(stream: String) = stream.split("\n\n").filter { it.startsWith("data: {") }.map { json(it.removePrefix("data: ")) }

    private fun ask(text: String, more: String) = """{"model":"m","messages":[{"role":"user","content":"$text"}],$more}"""

    @Test
    fun severalRepliesShareTheReadingOfTheirPrompt() {
        val runtime = FakeSharedRuntime { "Hello world" }
        val long = "x".repeat(900)
        serve(runtime) { post, _ ->
            val body = json(post("/v1/chat/completions", ask(long, """"n":4""")).bodyAsText())
            assertEquals(listOf(0, 1, 2, 3), body.list("choices").map { it.number("index") })
            assertTrue(body.list("choices").all { it.part("message").text("content") == "Hello world" && it.text("finish_reason") == "stop" })
            // The prompt counts once, the replies one by one.
            assertTrue(body.part("usage").number("prompt_tokens") in 900 until 1_800)
            assertEquals(4 * "Hello world.".length, body.part("usage").number("completion_tokens"))
            assertTrue(
                runtime.sessions.single().steps.sumOf {
                    it.sum()
                } < 2 * long.length,
                "The prompt was read more than once: ${runtime.sessions.single().steps}",
            )
        }
    }

    @Test
    fun aStreamSaysWhichReplyEachPieceBelongsTo() = serve(FakeSharedRuntime { "Hello world" }) { post, _ ->
        val text = post("/v1/chat/completions", ask("Hi", """"n":3,"stream":true,"stream_options":{"include_usage":true}""")).bodyAsText()
        val chunks = chunks(text)
        val pieces = chunks.flatMap { it.list("choices") }
        for (index in 0..2) {
            val own = pieces.filter { it.number("index") == index }
            assertEquals("Hello world", own.joinToString("") { it.part("delta")["content"]?.jsonPrimitive?.content.orEmpty() })
            assertEquals("assistant", own.first().part("delta").text("role"))
            assertEquals(1, own.count { it.text("finish_reason") == "stop" })
        }
        assertEquals(1, chunks.map { it.text("id") }.distinct().size)
        // The cost of all of them, once, behind the last.
        assertEquals(listOf(chunks.last()), chunks.filter { "usage" in it })
        assertEquals(3 * "Hello world.".length, chunks.last().part("usage").number("completion_tokens"))
        assertEquals(1, Regex("data: \\[DONE]").findAll(text).count())
    }

    /** Also with a file that holds one conversation: the replies are then written one after the other. */
    @Test
    fun everyPromptOfACompletionGetsItsReplies() = serve(FakeRuntime(reply = { listOf(" to $it", "<|im_end|>") })) { post, _ ->
        val body = json(post("/v1/completions", """{"model":"m","prompt":["one","two"],"n":2}""").bodyAsText())
        assertEquals(listOf(0 to " to one", 1 to " to one", 2 to " to two", 3 to " to two"), body.list("choices").map { it.number("index") to it.text("text") })
    }

    @Test
    fun moreThanAClientMayHaveIsSaidAtOnce() = serve(FakeSharedRuntime { "Hello" }, EngineConfig(maxPerClient = 4)) { post, status ->
        for ((path, body, param) in listOf(
            Triple("/v1/chat/completions", ask("Hi", """"n":5"""), "n"),
            Triple("/v1/chat/completions", ask("Hi", """"n":0"""), "n"),
            Triple("/v1/completions", """{"model":"m","prompt":["a","b","c","d","e"]}""", "prompt"),
            Triple("/v1/completions", """{"model":"m","prompt":[]}""", "prompt"),
        )) {
            val response = post(path, body)
            assertEquals(HttpStatusCode.BadRequest, response.status, body)
            assertEquals(param, json(response.bodyAsText()).part("error").text("param"))
        }
        assertEquals(0, status().part("totals").number("completed"))
    }

    @Test
    fun oneThatIsRefusedTakesTheOthersAlong() {
        val gate = CountDownLatch(1)
        // One is held by the runtime and one may wait: the third is refused.
        serve(FakeRuntime().apply { hang = gate }, EngineConfig(maxQueued = 2)) { post, status ->
            assertEquals(HttpStatusCode.ServiceUnavailable, post("/v1/chat/completions", ask("Hi", """"n":4""")).status)
            gate.countDown()
            while (status().text("lane") != "idle") delay(1)
            assertEquals(0, status().part("totals").number("completed"))
        }
    }

    @Test
    fun oneThatFailsEndsTheOthers() = serve(FakeRuntime(window = 60).apply { tokenDelayMs = 200 }, window = 60) { post, status ->
        val long = "word ".repeat(30)
        assertEquals(HttpStatusCode.BadRequest, post("/v1/completions", """{"model":"m","prompt":["$long","b","c"]}""").status)
        while (status().text("lane") != "idle") delay(1)
        assertEquals(0, status().part("totals").number("completed"))
    }
}
