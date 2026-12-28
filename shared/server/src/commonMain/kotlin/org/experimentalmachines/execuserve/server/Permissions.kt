package org.experimentalmachines.execuserve.server

import io.ktor.server.application.ApplicationCall
import io.ktor.util.AttributeKey
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.experimentalmachines.execuserve.api.ApiError
import org.experimentalmachines.execuserve.api.HttpStatus

/**
 * What the caller's key may do, set by [client] when it lets the caller in. Read before that,
 * it is an error rather than a default, so a route that forgets to identify its caller fails
 * closed instead of granting anything.
 */
internal val ApplicationCall.permissions: KeyPermissions
    get() = attributes.getOrNull(PERMISSIONS) ?: error("The caller's permissions were read before the caller was identified.")

internal fun ApplicationCall.grant(permissions: KeyPermissions) = attributes.put(PERMISSIONS, permissions)

/** The caller, who must be allowed to ask for answers. */
internal fun ApplicationCall.requireChat() {
    if (!permissions.chat) {
        throw forbidden("This key may not ask for answers. Allow Chat for it in ExecuServe (Settings, API keys).", "permission_denied")
    }
}

/** The caller, who must be allowed to load and unload models for every app on the phone. */
internal fun ApplicationCall.requireLoadUnload() {
    if (!permissions.mayLoadUnload) {
        throw forbidden(
            "This key may not load or unload models: every app on this phone shares them. " +
                if (permissions.phoneMinutes != null) "A key with a phone time limit never may." else "Allow it in ExecuServe (Settings, API keys).",
            "permission_denied",
        )
    }
}

/** [model], resolved to its id, must be one the caller's key may use. */
internal fun ApplicationCall.requireModel(model: String) {
    val allowed = permissions.models ?: return
    if (model !in allowed) {
        throw forbidden(
            "This key may not use the model '$model'." +
                if (allowed.isEmpty()) " It may use no model." else " It may use: ${allowed.sorted().joinToString(", ")}.",
            "model_not_permitted",
            "model",
        )
    }
}

/** For status: what the caller may do, so an app can offer only what its key allows. */
internal fun KeyPermissions.toJson(): JsonObject = JsonObject(
    mapOf(
        "chat" to JsonPrimitive(chat),
        "load_unload" to JsonPrimitive(mayLoadUnload),
        "models" to (models?.sorted()?.map(::JsonPrimitive)?.let(::JsonArray) ?: JsonNull),
    ),
)

private fun forbidden(message: String, code: String, param: String? = null) = ApiError(HttpStatus.FORBIDDEN, "permission_error", message, code, param)

private val PERMISSIONS = AttributeKey<KeyPermissions>("execuserve.permissions")
