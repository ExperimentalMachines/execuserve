package org.experimentalmachines.execuserve.server

import io.ktor.server.application.ApplicationCall
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.RoutingPipelineCall
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.experimentalmachines.execuserve.api.ApiError
import org.experimentalmachines.execuserve.engine.ClientId
import org.experimentalmachines.execuserve.engine.EngineStatus
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.Units

/** A route selects a model, not another scheduler or security boundary. */
internal fun ApplicationCall.hostedModel(ctx: ServerContext): ModelEntry? {
    val name = routeParameters["hostedModel"] ?: return null
    return ctx.engine.resolve(name) ?: throw ApiError.modelNotFound(name, emptyList())
}

/** Ktor's merged parameters prefer query values; only route captures may select models. */
internal val ApplicationCall.routeParameters
    get() = when (this) {
        is RoutingCall -> pathParameters
        is RoutingPipelineCall -> pathParameters
        else -> error("Model routes require a routing call")
    }

/** The models this route serves that the caller's key may use. */
internal fun ApplicationCall.hostedModels(ctx: ServerContext): List<ModelEntry> =
    (hostedModel(ctx)?.let(::listOf) ?: ctx.engine.installed()).filter { permissions.allows(it.id) }

/** Resolve aliases before comparing, so a scoped endpoint accepts its model's aliases. */
internal fun ApplicationCall.resolveModel(ctx: ServerContext, name: String, fromBody: Boolean = true): ModelEntry {
    val scope = hostedModel(ctx)
    // On a model's own endpoint, a request body's name this server does not know (an app's
    // fixed "gpt-4o", or nothing) means that model: the base URL already chose it. A name in
    // the path is an address, and a wrong one is an error (/models/A/v1/models/typo must not
    // answer A, nor unload A). Naming another installed model is a mistake worth saying.
    val entry = ctx.engine.resolve(name)
        ?: scope?.takeIf { fromBody }
        ?: throw ApiError.modelNotFound(name, hostedModels(ctx).map { it.id })
    if (scope != null && entry.id != scope.id) {
        throw ApiError.badRequest(
            "This endpoint hosts '${scope.id}'. Use its model ID or another model's endpoint.",
            "model",
            "model_endpoint_mismatch",
        )
    }
    // Checked on the id an alias or a model's endpoint resolved to, so no other name reaches it.
    requireModel(entry.id)
    return entry
}

/**
 * Queue, lane and totals remain global: all routes share the phone's compute budget. Another
 * key's request shows that the phone is busy and how far along it is, but not whose it is or
 * how long its prompt or cached conversation was; a key sees its own recent requests only.
 */
internal fun ApplicationCall.visibleStatus(ctx: ServerContext, clientId: String): EngineStatus {
    val scope = hostedModel(ctx)?.id
    val status = ctx.engine.status.value
    return status.copy(
        jobs = status.jobs.filter { scope == null || it.model == scope }
            .map { if (it.clientId == clientId) it else it.copy(client = "", promptChars = 0, prefilledChars = 0, cachedTokens = 0) },
        // How many tokens a model holds is the size of somebody's conversation: not shown,
        // since the holder is not recorded here (codex review).
        resident = status.resident.filter { scope == null || it.id == scope }.map { it.copy(heldTokens = 0) },
        broken = status.broken.filterKeys { scope == null || it == scope },
        recent = status.recent.filter { it.clientId == clientId && (scope == null || it.model == scope) }.take(RECENT_SHOWN),
    )
}

internal suspend fun ApplicationCall.statusBody(ctx: ServerContext, client: ClientId): JsonObject {
    val body = StatusJson.of(visibleStatus(ctx, client.id), ctx.version, ctx.threads())
    val left = ctx.engine.timeLeftMs(client)
    return JsonObject(
        body + buildMap {
            put("scheduler_scope", JsonPrimitive("server"))
            put("permissions", permissions.toJson())
            // The caller's own, and only when it has a limit.
            left?.let {
                put(
                    "phone_time",
                    JsonObject(
                        mapOf(
                            "minutes_per_hour" to JsonPrimitive(permissions.phoneMinutes),
                            "seconds_left" to JsonPrimitive(it.coerceAtLeast(0) / Units.MS_PER_SECOND),
                        ),
                    ),
                )
            }
            hostedModel(ctx)?.let { put("model_scope", JsonPrimitive(it.id)) }
        },
    )
}

/** A caller's own recent requests, as `/v1/execuserve/status` lists them. */
private const val RECENT_SHOWN = 50
