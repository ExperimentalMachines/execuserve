package org.experimentalmachines.execuserve.app.settings

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import org.experimentalmachines.execuserve.server.ApiKey
import org.experimentalmachines.execuserve.server.KeyPermissions

/**
 * The API keys as DataStore holds them: one JSON list, read and written only here.
 *
 * A key's permissions are written in full, so a stored key means what it meant when it was
 * saved; only a phone time limit may be missing, and is then no limit. A version of the app from before permissions ignores them, and writing
 * the list from that version drops them: after such a downgrade a key is read as legacy again.
 */
internal object KeyCodec {
    @Serializable
    private data class StoredKey(
        val id: String,
        val name: String,
        val secret: String,
        /** Made for a browser signed in by the phone's camera; only the newest are kept once one signs in. */
        val browser: Boolean = false,
        /** Absent in keys stored before keys had permissions: see [decode]. */
        val permissions: StoredPermissions? = null,
    )

    @Serializable
    private data class StoredPermissions(val chat: Boolean, val loadUnload: Boolean, val models: List<String>?, val phoneMinutes: Int? = null)

    private val json = Json { ignoreUnknownKeys = true }
    private val list = ListSerializer(StoredKey.serializer())

    /**
     * A key stored before keys had permissions keeps what it could do then, so no app that
     * loads or unloads stops working on an update; a browser's never needed more than chat.
     */
    fun decode(raw: String?): List<ApiKey> = stored(raw).map { key ->
        val legacy = if (key.browser) KeyPermissions.CHAT else KeyPermissions.FULL
        ApiKey(key.id, key.name, key.secret, key.permissions?.let { KeyPermissions(it.chat, it.loadUnload, it.models?.toSet(), it.phoneMinutes) } ?: legacy)
    }

    /**
     * [keys] as stored, each keeping the browser mark it had in [before]: a rename or a revoke
     * elsewhere must not turn a browser key into one that is never pruned.
     */
    fun encode(keys: List<ApiKey>, before: String?): String {
        val browsers = stored(before).filter { it.browser }.map { it.id }.toSet()
        return write(keys.map { it.toStored(browser = it.id in browsers) })
    }

    /** [raw] with [key] added as a browser's. */
    fun withBrowserKey(raw: String?, key: ApiKey): String = write(stored(raw) + key.toStored(browser = true))

    /** [raw] without the oldest browser keys beyond [keep]; null when none goes. */
    fun keepingNewestBrowserKeys(raw: String?, keep: Int): String? {
        val all = stored(raw)
        val browsers = all.filter { it.browser }
        val dropped = browsers.take((browsers.size - keep).coerceAtLeast(0)).map { it.id }.toSet()
        return if (dropped.isEmpty()) null else write(all.filterNot { it.id in dropped })
    }

    private fun ApiKey.toStored(browser: Boolean) =
        StoredKey(id, name, secret, browser, with(permissions) { StoredPermissions(chat, loadUnload, models?.sorted(), phoneMinutes) })

    private fun stored(raw: String?): List<StoredKey> = raw?.let { runCatching { json.decodeFromString(list, it) }.getOrNull() }.orEmpty()

    private fun write(keys: List<StoredKey>): String = json.encodeToString(list, keys)
}
