package org.experimentalmachines.execuserve.server

import org.experimentalmachines.execuserve.engine.ClientId
import org.experimentalmachines.execuserve.engine.Units

/** A request body larger than this is refused before it is read: 4 MiB fits any chat. */
const val DEFAULT_MAX_BODY_BYTES = 4 * Units.BYTES_PER_MIB

/** Where the server listens. */
enum class BindMode {
    /** `127.0.0.1` and `::1`: apps on this device only. */
    LOOPBACK,

    /** Every interface, dual-stack. Plain HTTP: see ARCHITECTURE.md, "Exposure". */
    NETWORK,
}

data class ServerSettings(
    val port: Int = 8080,
    val bind: BindMode = BindMode.LOOPBACK,
    /**
     * Let loopback callers in without a key, with [KeyPermissions.CHAT]. Off by default: any
     * app can reach loopback.
     */
    val openLoopback: Boolean = false,
    /** Browser origins allowed by CORS; empty turns CORS off. */
    val corsOrigins: List<String> = emptyList(),
    /** Extra names the `Host` header may carry, such as a Tailscale MagicDNS name. */
    val extraHosts: Set<String> = emptySet(),
    /** Skip the `Host` check entirely, for a reverse proxy that rewrites it. */
    val anyHost: Boolean = false,
    val maxBodyBytes: Long = DEFAULT_MAX_BODY_BYTES,
    val idleTimeoutSeconds: Int = 45,
)

/**
 * What one key may do. Every key that is let in may list the models it may use, read the
 * server's status and its own runs; these decide the rest.
 *
 * Models are shared by every app on the phone: a load can push out the model another app is
 * using, and an unload makes its next request wait and lose its cache. [loadUnload] keeps a
 * key from doing either on purpose. A request still loads the model it asks for, as it must to
 * be answered, and that can push out another; [models] limits which models those are.
 */
data class KeyPermissions(
    /** Ask for answers: Chat Completions, Completions, Responses, Messages, and their helpers. */
    val chat: Boolean = true,
    /** `POST /v1/execuserve/models/{id}/load` and `/unload`. */
    val loadUnload: Boolean = false,
    /** The model ids this key may use, or null for every model, including ones installed later. */
    val models: Set<String>? = null,
    /**
     * Minutes an hour this key's requests may hold the phone, or null for no limit
     * ([org.experimentalmachines.execuserve.engine.PhoneTime]).
     */
    val phoneMinutes: Int? = null,
) {
    fun allows(model: String): Boolean = models == null || model in models

    /** A direct load or unload holds the phone too, and is not charged: a limited key may do neither. */
    val mayLoadUnload: Boolean get() = loadUnload && phoneMinutes == null

    companion object {
        /** What every key could do before keys had permissions, and still can when made so. */
        val FULL = KeyPermissions(chat = true, loadUnload = true)

        /**
         * A new key, a browser's, and a caller without a key: answers from every model, and no
         * load or unload. Its requests still load the model they ask for.
         */
        val CHAT = KeyPermissions()
    }
}

/** One issued key. [id] is stable and is the client's identity for limits and logs. */
data class ApiKey(val id: String, val name: String, val secret: String, val permissions: KeyPermissions = KeyPermissions.FULL) {
    /** This key as the engine knows it: whose requests they are, and how long they may hold the phone. */
    val client: ClientId get() = ClientId("key:$id", name, permissions.phoneMinutes?.let { it * Units.MS_PER_MINUTE })
}

/** Looks up the key a request presented. */
fun interface KeyVerifier {
    fun verify(presented: String): ApiKey?
}

/** A fixed set of keys, compared in constant time. */
class StaticKeys(private val keys: List<ApiKey>) : KeyVerifier {
    override fun verify(presented: String): ApiKey? {
        var found: ApiKey? = null
        // Every key is compared in full whatever matches, so timing says nothing about which.
        for (key in keys) if (constantTimeEquals(key.secret, presented)) found = key
        return found
    }
}

internal fun constantTimeEquals(a: String, b: String): Boolean {
    var diff = a.length xor b.length
    val length = maxOf(a.length, b.length)
    for (i in 0 until length) {
        val x = if (i < a.length) a[i].code else 0
        val y = if (i < b.length) b[i].code else 0
        diff = diff or (x xor y)
    }
    return diff == 0
}
