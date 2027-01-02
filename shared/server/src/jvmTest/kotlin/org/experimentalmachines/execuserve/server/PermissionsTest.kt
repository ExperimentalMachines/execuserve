package org.experimentalmachines.execuserve.server

import io.ktor.client.HttpClient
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.experimentalmachines.execuserve.engine.Engine
import org.experimentalmachines.execuserve.engine.FailureKind
import org.experimentalmachines.execuserve.engine.JobRecord
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.ModelFiles
import org.experimentalmachines.execuserve.engine.StaticModelSource
import org.experimentalmachines.execuserve.testing.FakeRuntime
import java.util.concurrent.Executors
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a key may do is decided by its permissions, on every route that does it. */
class PermissionsTest {
    private val models = listOf(
        ModelEntry("alpha", ModelFiles("/alpha.pte", "/alpha.json"), "qwen3", 1, 4096, setOf("first")),
        ModelEntry("vendor/beta", ModelFiles("/beta.pte", "/beta.json"), "qwen3", 1, 4096, setOf("second")),
    )
    private val full = ApiKey("full", "Full", "sk-full", KeyPermissions.FULL)
    private val chat = ApiKey("chat", "Chat", "sk-chat", KeyPermissions.CHAT)
    private val alphaOnly = ApiKey("alpha", "Alpha only", "sk-alpha", KeyPermissions(models = setOf("alpha")))
    private val watcher = ApiKey("watch", "Watcher", "sk-watch", KeyPermissions(chat = false))
    private val alphaManager = ApiKey("manager", "Alpha manager", "sk-manager", KeyPermissions(loadUnload = true, models = setOf("alpha")))

    private val limited = ApiKey("limited", "Limited", "sk-limited", KeyPermissions(loadUnload = true, phoneMinutes = 5))

    private fun serve(settings: ServerSettings = ServerSettings(), past: List<JobRecord> = emptyList(), block: suspend (HttpClient, Engine) -> Unit) =
        testApplication {
            val dispatcher = Executors.newSingleThreadExecutor().asCoroutineDispatcher()
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val engine = Engine(FakeRuntime(), StaticModelSource(models), dispatcher, scope, pastRuns = past)
            engine.start()
            val ctx =
                ServerContext(engine, settings, StaticKeys(listOf(full, chat, alphaOnly, watcher, alphaManager, limited)), {
                    emptySet()
                }, "test", { 1_700_000_000 })
            application { execuServe(ctx) }
            val http = createClient { defaultRequest { if (HttpHeaders.Host !in headers) header(HttpHeaders.Host, "localhost:8080") } }
            try {
                block(http, engine)
            } finally {
                engine.stop(0)
                scope.cancel()
                dispatcher.close()
            }
        }

    private suspend fun HttpClient.read(path: String, key: ApiKey) = get(path) { header(HttpHeaders.Authorization, "Bearer ${key.secret}") }

    private suspend fun HttpClient.send(path: String, key: ApiKey?, body: String = "{}", anthropic: Boolean = false) = post(path) {
        if (key != null) header(if (anthropic) "x-api-key" else HttpHeaders.Authorization, if (anthropic) key.secret else "Bearer ${key.secret}")
        contentType(ContentType.Application.Json)
        setBody(body)
    }

    private fun chatBody(model: String) = """{"model":"$model","messages":[{"role":"user","content":"Hi"}],"max_tokens":5}"""
    private fun json(text: String) = Json.parseToJsonElement(text).jsonObject
    private suspend fun HttpResponse.error(): JsonObject = json(bodyAsText())["error"]!!.jsonObject
    private suspend fun HttpResponse.code() = error()["code"]!!.jsonPrimitive.content
    private fun Engine.resident() = status.value.resident.map { it.id }

    @Test
    fun onlyAKeyAllowedToMayLoadOrUnload() = serve { http, engine ->
        assertEquals(HttpStatusCode.OK, http.send("/v1/execuserve/models/alpha/load", full).status)
        assertEquals(listOf("alpha"), engine.resident())
        for (key in listOf(chat, alphaOnly, watcher)) {
            for (action in listOf("load", "unload")) {
                // Refused before the model is even looked up, so a refusal names no model.
                for (model in listOf("alpha", "second", "typo")) {
                    val refused = http.send("/v1/execuserve/models/$model/$action", key)
                    assertEquals(HttpStatusCode.Forbidden, refused.status, "${key.name} $action $model")
                    assertEquals("permission_denied", refused.code())
                    assertEquals("permission_error", refused.error()["type"]!!.jsonPrimitive.content)
                }
                // Not on a model's own endpoint either.
                assertEquals(HttpStatusCode.Forbidden, http.send("/models/alpha/v1/execuserve/models/alpha/$action", key).status)
            }
        }
        assertEquals(listOf("alpha"), engine.resident(), "no refused call changed what is in memory")
        assertEquals(HttpStatusCode.OK, http.send("/v1/execuserve/models/alpha/unload", full).status)
        assertEquals(emptyList(), engine.resident())
    }

    /** [limited], after a run that held the phone for [laneMs]. */
    private fun ran(laneMs: Long) = JobRecord(
        "r", "alpha", "Limited", System.currentTimeMillis(), null, FailureKind.CLIENT_GONE, 0, 0, 0, 0, laneMs, clientId = limited.client.id,
    )

    @Test
    fun aKeyOutOfPhoneTimeIsToldWhenToComeBackOnEveryRouteThatAsks() = serve(past = listOf(ran(7 * 60_000))) { http, _ ->
        // Refused before the body is read: this one is not even JSON.
        for (path in listOf("/v1/chat/completions", "/v1/completions", "/v1/responses", "/v1/messages")) {
            val refused = http.send(path, limited, "not json", anthropic = path.endsWith("messages"))
            assertEquals(HttpStatusCode.TooManyRequests, refused.status, path)
            // Two minutes over, at five minutes an hour.
            assertTrue(refused.headers["Retry-After"]!!.toInt() in 24 * 60 - 5..24 * 60 + 1, refused.headers["Retry-After"])
            assertEquals("false", refused.headers["x-should-retry"], path)
        }
        assertEquals("rate_limit_exceeded", http.send("/v1/chat/completions", limited, chatBody("alpha")).code())
        assertEquals(HttpStatusCode.OK, http.send("/v1/chat/completions", chat, chatBody("alpha")).status, "another key is not touched")
        val time = json(http.read("/v1/execuserve/status", limited).bodyAsText())["phone_time"]!!.jsonObject
        assertEquals("5", time["minutes_per_hour"]!!.jsonPrimitive.content)
        assertEquals("0", time["seconds_left"]!!.jsonPrimitive.content)
        assertFalse("phone_time" in json(http.read("/v1/execuserve/status", chat).bodyAsText()), "a key without a limit has no such field")
    }

    @Test
    fun aShortWaitIsLeftToTheSdkAndALimitedKeyLoadsNothingDirectly() = serve(past = listOf(ran(5 * 60_000 + 500))) { http, engine ->
        val refused = http.send("/v1/chat/completions", limited, chatBody("alpha"))
        assertEquals(HttpStatusCode.TooManyRequests, refused.status)
        assertTrue(refused.headers["Retry-After"]!!.toInt() in 1..60)
        assertEquals(null, refused.headers["x-should-retry"])
        // Whatever its permissions say: a direct load holds the phone and is not charged.
        assertEquals(HttpStatusCode.Forbidden, http.send("/v1/execuserve/models/alpha/load", limited).status)
        assertEquals(emptyList(), engine.resident())
        val may = json(http.read("/v1/execuserve/status", limited).bodyAsText())["permissions"]!!.jsonObject
        assertEquals("false", may["load_unload"]!!.jsonPrimitive.content)
    }

    @Test
    fun aKeyThatMayLoadMayLoadOnlyItsOwnModels() = serve { http, engine ->
        assertEquals(HttpStatusCode.OK, http.send("/v1/execuserve/models/vendor%2Fbeta/load", full).status)
        for ((action, model) in listOf("load" to "second", "unload" to "second", "unload" to "vendor%2Fbeta", "load" to "first")) {
            val reply = http.send("/v1/execuserve/models/$model/$action", alphaManager)
            if (model == "first") {
                assertEquals(HttpStatusCode.OK, reply.status, "$action $model")
            } else {
                assertEquals(HttpStatusCode.Forbidden, reply.status, "$action $model")
                assertEquals("model_not_permitted", reply.code())
            }
        }
        assertEquals(setOf("alpha", "vendor/beta"), engine.resident().toSet(), "only its own model was loaded, and the other stayed")
    }

    @Test
    fun aKeyWithoutChatCanWatchButNotAsk() = serve { http, engine ->
        val routes = listOf(
            Triple("/v1/chat/completions", chatBody("alpha"), false),
            Triple("/v1/completions", """{"model":"alpha","prompt":"Hi","max_tokens":5}""", false),
            Triple("/v1/responses", """{"model":"alpha","input":"Hi","max_output_tokens":5}""", false),
            Triple("/apply-template", chatBody("alpha"), false),
            Triple("/v1/messages", """{"model":"alpha","max_tokens":5,"messages":[{"role":"user","content":"Hi"}]}""", true),
            Triple("/v1/messages/count_tokens", """{"model":"alpha","messages":[{"role":"user","content":"Hi"}]}""", true),
        )
        for ((path, body, anthropic) in routes) {
            for (prefix in listOf("", "/models/alpha")) {
                val refused = http.send(prefix + path, watcher, body, anthropic)
                assertEquals(HttpStatusCode.Forbidden, refused.status, prefix + path)
                val text = refused.bodyAsText()
                if (anthropic) {
                    // In Anthropic's shape, which its SDKs map to PermissionDeniedError.
                    assertEquals("permission_error", json(text)["error"]!!.jsonObject["type"]!!.jsonPrimitive.content, text)
                } else {
                    assertEquals("permission_denied", refused.code())
                }
            }
        }
        assertEquals(0, engine.status.value.totals.completed)
        assertEquals(emptyList(), engine.resident(), "a refused request loads nothing")
        // What it may still do: list models, read status and its own runs, scrape metrics.
        for (path in listOf("/v1/models", "/v1/models/alpha", "/v1/execuserve/status", "/v1/execuserve/runs", "/metrics")) {
            assertEquals(HttpStatusCode.OK, http.read(path, watcher).status, path)
        }
    }

    @Test
    fun aKeyLimitedToSomeModelsSeesAndUsesOnlyThose() = serve { http, engine ->
        val listed = json(http.read("/v1/models", alphaOnly).bodyAsText())["data"]!!.jsonArray
        assertEquals(listOf("alpha"), listed.map { it.jsonObject["id"]!!.jsonPrimitive.content })
        // Its alias works; the other model is refused by its id, its alias, and its own endpoint.
        assertEquals(HttpStatusCode.OK, http.send("/v1/chat/completions", alphaOnly, chatBody("first")).status)
        val elsewhere = listOf(
            "/v1/chat/completions" to "vendor/beta",
            "/v1/chat/completions" to "second",
            "/models/second/v1/chat/completions" to "gpt-4o",
        )
        for ((path, model) in elsewhere) {
            val refused = http.send(path, alphaOnly, chatBody(model))
            assertEquals(HttpStatusCode.Forbidden, refused.status, "$path $model")
            assertEquals("model_not_permitted", refused.code())
        }
        assertEquals(HttpStatusCode.Forbidden, http.read("/v1/models/second", alphaOnly).status)
        val message = """{"model":"second","max_tokens":5,"messages":[{"role":"user","content":"Hi"}]}"""
        val anthropic = http.send("/v1/messages", alphaOnly, message, anthropic = true)
        assertEquals(HttpStatusCode.Forbidden, anthropic.status)
        // A model it may not use is never loaded for it, so it cannot push another app's out.
        assertEquals(listOf("alpha"), engine.resident())
        // An unknown name lists only what this key may use.
        val missing = http.send("/v1/chat/completions", alphaOnly, chatBody("typo"))
        assertEquals("model_not_found", missing.code())
        assertFalse("vendor/beta" in missing.error()["message"]!!.jsonPrimitive.content)
        assertEquals(emptyList(), json(http.read("/models/second/v1/models", alphaOnly).bodyAsText())["data"]!!.jsonArray)
    }

    @Test
    fun statusTellsAKeyWhatItMayDo() = serve { http, _ ->
        fun permissions(text: String) = json(text)["permissions"]!!.jsonObject
        val chatOnly = permissions(http.read("/v1/execuserve/status", chat).bodyAsText())
        assertTrue(chatOnly["chat"]!!.jsonPrimitive.boolean)
        assertFalse(chatOnly["load_unload"]!!.jsonPrimitive.boolean)
        assertEquals(JsonNull, chatOnly["models"])
        val limited = permissions(http.read("/v1/execuserve/status", alphaOnly).bodyAsText())
        assertEquals(listOf("alpha"), limited["models"]!!.jsonArray.map { it.jsonPrimitive.content })
        assertTrue(permissions(http.read("/v1/execuserve/status", full).bodyAsText())["load_unload"]!!.jsonPrimitive.boolean)
    }

    @Test
    fun anAppWithoutAKeyMayOnlyChat() = serve(ServerSettings(openLoopback = true)) { http, engine ->
        assertEquals(HttpStatusCode.OK, http.send("/v1/chat/completions", null, chatBody("alpha")).status)
        val refused = http.send("/v1/execuserve/models/alpha/unload", null)
        assertEquals(HttpStatusCode.Forbidden, refused.status)
        assertEquals(listOf("alpha"), engine.resident())
    }

    @Test
    fun chatPermissionsAllowEveryModelAndNoLoading() {
        assertEquals(KeyPermissions(chat = true, loadUnload = false, models = null), KeyPermissions.CHAT)
        assertTrue(KeyPermissions.CHAT.allows("installed-later"))
        assertFalse(KeyPermissions(models = emptySet()).allows("alpha"))
    }
}
