package org.experimentalmachines.execuserve.engine

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Against Qwen3-0.6B's CPU builds as the POCO X8 Pro Max (12 GB) measured them on 2026-10-07. */
class ModelMemoryTest {
    private val gib = 1L shl 30
    private val file = 496_570_368L

    @Test
    fun theWindowsCacheIsMostOfWhatAModelTakesAndItMatchesWhatThePhoneMeasured() {
        // Measured: 1.06 GiB at 2k, 7.55 GiB at 32k, from files of the same size.
        val small = ModelMemory.needBytes("qwen3-0.6b-8da4w-gptq-2k", 2048, file)!!
        val large = ModelMemory.needBytes("experimentalmachines/Qwen3-0.6B-ExecuTorch", 32_768, file)!!
        // Never below what the phone measured, and not far above it: erring high is the point.
        assertTrue(small in (1.06 * gib).toLong()..(1.06 * 1.2 * gib).toLong(), "$small")
        assertTrue(large in (7.55 * gib).toLong()..(7.55 * 1.1 * gib).toLong(), "$large")
        // A 12 GB phone can spare about 7.3 GiB: the 32k build is a risk there and loads all the
        // same, the 2k one is not. On a phone with 6 GB in all it could never be held.
        val total = 11L * gib
        assertEquals(ModelMemory.Fit.RISKY, ModelMemory.fit(large, total, 6 * gib))
        assertEquals(ModelMemory.Fit.COMFORTABLE, ModelMemory.fit(small, total, 6 * gib))
        assertEquals(ModelMemory.Fit.TIGHT, ModelMemory.fit(small, total, gib))
        assertEquals(ModelMemory.Fit.WONT_FIT, ModelMemory.fit(large, 6 * gib, 5 * gib))
    }

    @Test
    fun theLongestNameWinsAndUnknownModelsGetNoEstimate() {
        assertEquals(ModelMemory.Shape(28, 2, 128), ModelMemory.shapeFor("Qwen2.5-Math-1.5B-Instruct-ExecuTorch"))
        assertEquals(ModelMemory.Shape(6, 8, 64), ModelMemory.shapeFor("lfm2.5-1.2b-instruct-heretic-8da4w-2k"))
        assertNull(ModelMemory.needBytes("gemma-2b", 2048, file))
        assertNull(ModelMemory.needBytes("qwen3-0.6b", null, file))
    }

    @Test
    fun anInt8CacheIsNamedByItsTagAndCostsAboutAQuarterOfTheFloatOne() {
        val qwen = "Qwen3-1.7B-8da4w-gptq-32k"
        assertEquals(ModelMemory.KvCache.INT8, ModelMemory.kvCacheFor("q8kv-$qwen"))
        assertEquals(ModelMemory.KvCache.INT8, ModelMemory.kvCacheFor("qwen3-1.7b-q8kv-8da4w-gptq-32k"))
        assertEquals(ModelMemory.KvCache.FLOAT32, ModelMemory.kvCacheFor("f32kv-$qwen"))
        assertEquals(ModelMemory.KvCache.FLOAT32, ModelMemory.kvCacheFor(qwen))
        // The tag is not part of the model's name: the shape still resolves.
        assertEquals(ModelMemory.Shape(16, 8, 64), ModelMemory.shapeFor("q8kv-Llama-3.2-1B-Instruct-8da4w-gptq-2k"))
        assertEquals(ModelMemory.Shape(28, 8, 128), ModelMemory.shapeFor("q8kv.Qwen3-1.7B-8da4w-gptq-32k"))
        // 28 layers, 8 heads, 128 values: float is 4 bytes a value, int8 is 1 plus two floats a token and head.
        val shape = ModelMemory.Shape(28, 8, 128)
        assertEquals(7_516_192_768L, ModelMemory.cacheBytes(shape, 32_768, ModelMemory.KvCache.FLOAT32))
        assertEquals(1_996_488_704L, ModelMemory.cacheBytes(shape, 32_768, ModelMemory.KvCache.INT8))
        // The int8 build of a 1.2 GB file at 32k needs about what the KV study's phone held (3.3 GiB).
        val need = ModelMemory.needBytes("q8kv-$qwen", 32_768, 1_233_219_584L)!!
        assertTrue(need in (3.2 * gib).toLong()..(3.45 * gib).toLong(), "$need")
        assertEquals(ModelMemory.Fit.COMFORTABLE, ModelMemory.fit(need, 11L * gib, 6 * gib))
    }

    @Test
    fun theCacheWidthComesFromTheBuildIdEvenWhenTheSourceModelNamesNoTag() {
        // A catalog entry's source is the upstream model ("meta-llama/..."), which says nothing about the cache.
        val q8 = ModelEntry(
            "llama-3.2-1b-instruct-q8kv-8da4w-gptq-8k",
            ModelFiles("/a.pte", "/a.json"),
            "llama",
            960_000_000L,
            8192,
            source = "meta-llama/Llama-3.2-1B-Instruct",
        )
        val f32 = q8.copy(id = "llama-3.2-1b-instruct-8da4w-gptq-8k")
        val saved = ModelMemory.needFor(f32)!! - ModelMemory.needFor(q8)!!
        // 16 layers x 8 heads x 8192 tokens: float is 2 x 64 x 4 bytes a token and head, int8 is 2 x (64 + 8).
        val expected = 16L * 8 * 8192 * (2 * 64 * 4 - 2 * (64 + 8))
        assertEquals(expected, saved)
    }

    @Test
    fun anExplicitF32kvIdIsNotOverriddenByAQ8kvSource() {
        val base = ModelEntry(
            "llama-3.2-1b-instruct-f32kv-8da4w-gptq-8k",
            ModelFiles("/a.pte", "/a.json"),
            "llama",
            960_000_000L,
            8192,
            source = "alpharomercoma/Llama-3.2-1B-Instruct-q8kv-ExecuTorch",
        )
        val float = ModelMemory.needFor(base)!!
        val int8 = ModelMemory.needFor(base.copy(id = "llama-3.2-1b-instruct-q8kv-8da4w-gptq-8k"))!!
        // The f32kv id states a float cache outright, so it must need more than the same file tagged q8kv.
        assertEquals(16L * 8 * 8192 * (2 * 64 * 4 - 2 * (64 + 8)), float - int8)
    }

    /** Resident memory after a load and a 1,900-token prompt, emulator, 2026-12-28 (KiB from /proc). */
    @Test
    fun anEightBitCacheIsCountedAsOneAndSlidingLayersAreNot() {
        fun near(id: String, window: Int, file: Long, measuredKib: Long, slack: Double) {
            val need = ModelMemory.needBytes(id, window, file)!!
            val measured = measuredKib * 1024
            assertTrue(need >= measured * 0.95 && need <= measured * slack, "$id: $need against $measured")
        }
        near("qwen2.5-0.5b-instruct-q8kv-8da4w-gptq-32k", 32_768, 449_034_496, 809_724 + 186_840, 1.1)
        near("gemma-3-1b-it-q8kv-8da4w-gptq-32k", 32_768, 1_135_318_400, 931_428 + 157_772, 1.4)
        near("smollm2_135m_xnnpack_8da8w", 16_384, 173_005_952, 1_014_520 + 157_100, 1.1)
        near("gemma-3-1b-it-f32kv-8da4w-gptq-32k", 32_768, 1_135_230_848, 1_159_868 + 157_680, 1.35)
        // The install's id says which cache the build has, where its source names only the model.
        val entry = ModelEntry("qwen3-1.7b-q8kv-8da4w-gptq-32k", ModelFiles("/m", "/t"), sizeBytes = file, contextLength = 32_768, source = "Qwen/Qwen3-1.7B")
        assertEquals(ModelMemory.needBytes(entry.id, 32_768, file), ModelMemory.needFor(entry))
    }
}
