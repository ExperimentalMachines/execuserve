package org.experimentalmachines.execuserve.engine

import kotlin.test.Test
import kotlin.test.assertEquals

class ModelSourceTest {
    private fun model(id: String, vararg aliases: String) = ModelEntry(id, ModelFiles("$id.pte", "$id.json"), aliases = setOf(*aliases))

    @Test
    fun thePlainNameStaysWithTheUntaggedBuildAndGoesToAnEightBitOneAlone() {
        val plain = model("qwen3-1.7b-8da4w-gptq-4k", "qwen3-1.7b")
        val eightBit = model("qwen3-1.7b-q8kv-8da4w-gptq-4k", "qwen3-1.7b-q8kv", "qwen3-1.7b")
        val otherWindow = eightBit.copy(id = "qwen3-1.7b-q8kv-8da4w-gptq-32k")
        assertEquals(eightBit, StaticModelSource(listOf(eightBit)).resolve("qwen3-1.7b"))
        val both = StaticModelSource(listOf(eightBit, plain))
        assertEquals(plain, both.resolve("qwen3-1.7b"))
        assertEquals(eightBit, both.resolve("Qwen3-1.7B-q8kv"))
        assertEquals(null, StaticModelSource(listOf(eightBit, otherWindow)).resolve("qwen3-1.7b"))
    }
}
