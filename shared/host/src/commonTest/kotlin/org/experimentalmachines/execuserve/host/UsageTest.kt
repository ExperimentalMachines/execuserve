package org.experimentalmachines.execuserve.host

import org.experimentalmachines.execuserve.engine.FailureKind
import org.experimentalmachines.execuserve.engine.FinishReason
import org.experimentalmachines.execuserve.engine.JobRecord
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class UsageTest {
    private fun run(
        at: Long,
        client: String = "k1",
        name: String = "App",
        failed: Boolean = false,
        firstToken: Long = 0,
        prompt: Int = 0,
        cached: Int = 0,
        total: Long = 0,
        queue: Long = 0,
    ) = JobRecord(
        "r$at", "m", name, at, if (failed) null else FinishReason.STOP, if (failed) FailureKind.CANCELLED else null,
        promptTokens = prompt, completionTokens = 0, cachedTokens = cached, queueMs = queue, totalMs = total, firstTokenMs = firstToken, clientId = client,
    )

    @Test
    fun theFiguresAreMediansAndSharesOfWhatWasMeasured() {
        val usage =
            Usage(
                listOf(
                    run(1, firstToken = 100, prompt = 300, cached = 150),
                    run(2, firstToken = 9_000, prompt = 100),
                    run(3, firstToken = 200),
                    run(4, failed = true),
                ),
            )
        assertEquals(3, usage.completed)
        assertEquals(1, usage.notCompleted)
        assertEquals(200, usage.firstTokenMs)
        assertEquals(0.375, usage.cachedShare)
        assertNull(usage.decodeTokensPerSecond)
        assertNull(Usage(emptyList()).firstTokenMs)
        assertNull(Usage(emptyList()).cachedShare)
    }

    @Test
    fun eachRequestFallsInTheSlotItFinishedIn() {
        val slots = Usage.over(listOf(run(99), run(100), run(199), run(200), run(5_000)), starts = listOf(100, 200, 300))
        assertEquals(listOf(2, 1, 1), slots.map { it.runs.size })
    }

    @Test
    fun clientsAreRankedByTheTimeTheyHeldThePhoneUnderTheirLatestName() {
        val shares = Usage.byClient(
            listOf(
                run(1, "k1", "Old name", total = 500),
                run(2, "k1", "New name", total = 700, queue = 100),
                run(3, "k2", "Laptop", total = 5_000, queue = 1_000),
            ),
        )
        assertEquals(listOf("Laptop" to 4_000L, "New name" to 1_100L), shares.map { (name, usage) -> name to usage.laneMs })
    }
}
