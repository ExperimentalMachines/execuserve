package org.experimentalmachines.execuserve.catalog

import kotlin.test.Test
import kotlin.test.assertEquals

class BuildNameTest {
    @Test
    fun anIdIsReadAsAModelAndWhatSetsItsBuildApart() {
        assertEquals(BuildName("gemma-3-1b-it", 32_768, true, null), BuildName.of("gemma-3-1b-it-q8kv-8da4w-gptq-32k"))
        assertEquals(BuildName("qwen3-1.7b", 2_048, false, null), BuildName.of("qwen3-1.7b-f32kv-8da4w-gptq-2k"))
        assertEquals(BuildName("smollm2-360m-instruct", 2_048, null, null), BuildName.of("smollm2-360m-instruct-8da4w-gptq-2k"))
        assertEquals(BuildName("qwen3-1.7b", 4_096, null, HfCatalog.QNN), BuildName.of("qwen3-1.7b-qnn-hybrid-4k"))
        assertEquals(BuildName("qwen3-4b", 4_096, null, HfCatalog.NEUROPILOT), BuildName.of("qwen3-4b-neuropilot-a16w4-4k"))
        assertEquals(BuildName("smollm2_135m", null, null, null), BuildName.of("smollm2_135m_xnnpack_8da8w"))
        assertEquals(BuildName("qwen3-1.7b", null, null, null, shared = true), BuildName.of("qwen3-1.7b-shared-8da4w-gptq"))
        // A name that describes no build is the model's, whole.
        assertEquals(BuildName("phi-4-mini-instruct", null, null, null), BuildName.of("phi-4-mini-instruct"))
    }

    @Test
    fun weightsAreReadFromEveryWayTheExporterWritesThem() {
        assertEquals(4, weightBits("8da4w-gptq-g32, int8 embeddings, int4 codes solved with GPTQ, int8 KV cache"))
        assertEquals(32, weightBits("fp32 linears, int8 embeddings, int8 KV cache"))
        assertEquals(8, weightBits("NeuroPilot A16W8, 4 chunks"))
        assertEquals(4, weightBits("NeuroPilot A16W4KV8-GPTQ, 4 chunks"))
        assertEquals(null, weightBits("QNN HTP, ExecuTorch qwen3-1_7b recipe"))
        assertEquals(null, weightBits(null))
    }

    @Test
    fun twoBuildsThatWouldReadAlikeKeepTheirOwnWords() {
        val names = BuildName.of(listOf("m-8da4w-gptq-8k", "m-8da4w-8k", "m-q8kv-8da4w-8k"))
        assertEquals("8da4w-gptq-8k", names.getValue("m-8da4w-gptq-8k").rest)
        assertEquals("8da4w-8k", names.getValue("m-8da4w-8k").rest)
        assertEquals(null, names.getValue("m-q8kv-8da4w-8k").rest)
        assertEquals(setOf("m"), names.values.map { it.model }.toSet())
    }
}
