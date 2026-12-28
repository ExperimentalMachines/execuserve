package org.experimentalmachines.execuserve.app.settings

import org.experimentalmachines.execuserve.server.ApiKey
import org.experimentalmachines.execuserve.server.KeyPermissions
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** What is stored is what was set, and a key stored before permissions keeps what it could do. */
class KeyCodecTest {
    @Test
    fun keysStoredBeforePermissionsKeepWhatTheyCouldDo() {
        val before = """[{"id":"a","name":"Open WebUI","secret":"es-a"},{"id":"b","name":"Browser","secret":"es-b","browser":true}]"""
        val keys = KeyCodec.decode(before)
        assertEquals(KeyPermissions.FULL, keys[0].permissions)
        // A paired browser's chat page never loaded or unloaded anything.
        assertEquals(KeyPermissions.CHAT, keys[1].permissions)
    }

    @Test
    fun everyPermissionSurvivesAWriteAndARead() {
        val keys = listOf(
            ApiKey("a", "Every model", "es-a", KeyPermissions(chat = true, loadUnload = true, models = null)),
            // No model at all is not every model.
            ApiKey("b", "No model", "es-b", KeyPermissions(chat = true, loadUnload = false, models = emptySet())),
            ApiKey("c", "Two models", "es-c", KeyPermissions(chat = false, loadUnload = true, models = setOf("y", "x"))),
            ApiKey("d", "Limited", "es-d", KeyPermissions(phoneMinutes = 5)),
        )
        assertEquals(keys, KeyCodec.decode(KeyCodec.encode(keys, before = null)))
    }

    @Test
    fun aKeyStoredBeforeLimitsHasNone() {
        val before = """[{"id":"a","name":"App","secret":"es-a","permissions":{"chat":true,"loadUnload":false,"models":null}}]"""
        assertNull(KeyCodec.decode(before).single().permissions.phoneMinutes)
    }

    @Test
    fun aRewriteKeepsBrowserMarksAndPermissions() {
        val browser = ApiKey("b", "Browser", "es-b", KeyPermissions(models = setOf("x")))
        val withBrowser = KeyCodec.withBrowserKey(null, browser)
        val renamed = KeyCodec.decode(withBrowser).map { it.copy(name = "Laptop") }
        val rewritten = KeyCodec.encode(renamed, before = withBrowser)
        assertEquals(KeyPermissions(models = setOf("x")), KeyCodec.decode(rewritten).single().permissions)
        // Still a browser's: it is pruned with the others.
        assertTrue(KeyCodec.decode(KeyCodec.keepingNewestBrowserKeys(rewritten, keep = 0)).isEmpty())
    }

    @Test
    fun onlyTheOldestBrowserKeysBeyondTheLimitGo() {
        var raw: String? = KeyCodec.encode(listOf(ApiKey("app", "App", "es-app", KeyPermissions.CHAT)), before = null)
        for (i in 1..3) raw = KeyCodec.withBrowserKey(raw, ApiKey("b$i", "Browser $i", "es-b$i", KeyPermissions.CHAT))
        val kept = KeyCodec.decode(KeyCodec.keepingNewestBrowserKeys(raw, keep = 2)).map { it.id }
        assertEquals(listOf("app", "b2", "b3"), kept)
        assertNull(KeyCodec.keepingNewestBrowserKeys(raw, keep = 3))
    }

    @Test
    fun unreadableStorageIsNoKeysRatherThanACrash() {
        assertTrue(KeyCodec.decode("not json").isEmpty())
        assertTrue(KeyCodec.decode(null).isEmpty())
    }
}
