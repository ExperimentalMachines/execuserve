package org.experimentalmachines.execuserve.server

import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class ConversationsTest {
    private fun items(length: Int): List<JsonElement> = listOf(JsonPrimitive("x".repeat(length)))

    @Test
    fun oneKeyWithManyResponsesPushesOutItsOwn() = runBlocking<Unit> {
        val conversations = Conversations(clock = { 0 })
        val users = (1..100).map { "user $it" }
        users.forEach { conversations.put("first of $it", it, items(1_000)) }
        repeat(200) { conversations.put("agent $it", "agent", items(1_000_000)) }
        users.forEach { assertNotNull(conversations.get("first of $it", it), "the agent pushed out the response of $it") }
        assertNull(conversations.get("agent 0", "agent"))
        assertNotNull(conversations.get("agent 199", "agent"))
    }

    @Test
    fun allTogetherStayWithinTheTotalAndTheNewestStays() = runBlocking<Unit> {
        val conversations = Conversations(clock = { 0 }, maxTotalBytes = 10_000)
        repeat(20) { conversations.put("r$it", "user $it", items(1_000)) }
        assertEquals(9, (0..19).count { conversations.get("r$it", "user $it") != null })
        assertNotNull(conversations.get("r19", "user 19"))
        conversations.put("long", "someone new", items(8_000))
        assertNotNull(conversations.get("long", "someone new"))
    }
}
