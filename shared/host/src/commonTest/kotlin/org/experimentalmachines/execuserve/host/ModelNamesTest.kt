package org.experimentalmachines.execuserve.host

import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.ModelFiles
import kotlin.test.Test
import kotlin.test.assertEquals

class ModelNamesTest {
    private fun entry(id: String, alias: String? = null) = ModelEntry(id, ModelFiles("$id.pte", "$id.json"), aliases = setOfNotNull(alias))

    private val lfm32k = entry("lfm2.5-1.2b-instruct-8da4w-gptq-32k", "lfm2.5-1.2b-instruct")
    private val lfm4k = entry("lfm2.5-1.2b-instruct-8da4w-gptq-4k", "lfm2.5-1.2b-instruct")
    private val qwen = entry("qwen3-1.7b-8da4w-gptq-4k", "qwen3-1.7b")
    private val bare = entry("custom-export")

    @Test
    fun residentModelsComeFirstThenTheDefault() {
        val installed = listOf(lfm32k, lfm4k, qwen, bare)
        assertEquals(listOf(qwen, bare, lfm32k, lfm4k), ModelNames.hostedOrder(installed, resident = setOf(qwen.id), defaultModel = bare.id))
        assertEquals(installed, ModelNames.hostedOrder(installed, resident = emptySet(), defaultModel = null))
    }
}
