package org.experimentalmachines.execuserve.engine

/**
 * How much memory a model needs once loaded: not its file size. An ExecuTorch export plans
 * its KV cache for the whole window it was exported with and allocates it at load, before
 * any conversation. Measured on a POCO X8 Pro Max (2026-10-07), Qwen3-0.6B's CPU build took
 * 1.06 GB at a 2k window and 7.55 GB at 32k, from files of the same size; the arithmetic below
 * gives 1.16 and 7.75. That cache holds 32-bit floats. The builds named `q8kv` hold 8-bit
 * values, about a quarter of it: Qwen2.5-0.5B at 32k took 0.93 GB on the emulator
 * (2026-12-28), where counting floats said 1.5.
 *
 * The cache's shape (attention layers, KV heads, head size) is not in a .pte or in the
 * exporter's config, so it comes from each source model's published config.json, for the
 * models the catalog offers. A model this table does not know gets no estimate rather than
 * a guess. MediaTek builds keep their own arithmetic ([NpuMemory]).
 */
object ModelMemory {
    /**
     * Attention layers that cache the whole window, KV heads, head size. Not all layers: LFM2's
     * convolution layers keep no cache, and Gemma 3's and LFM3's sliding-window layers keep a
     * few hundred tokens whatever the window (Gemma 3 1B at 32k, emulator, 2026-12-28: a float
     * cache took 0.22 GB more than an 8-bit one, as its 4 full layers do; all 26 would be 1.2).
     */
    data class Shape(val attentionLayers: Int, val kvHeads: Int, val headDim: Int)

    /** From each model's config.json on Hugging Face (Llama 3.2's is gated; its values are Meta's model card). */
    private val SHAPES = mapOf(
        "qwen3-0.6b" to Shape(28, 8, 128),
        "qwen3-1.7b" to Shape(28, 8, 128),
        "qwen3-4b" to Shape(36, 8, 128),
        "qwen2.5-0.5b" to Shape(24, 2, 64),
        "qwen2.5-1.5b" to Shape(28, 2, 128),
        "qwen2.5-math-1.5b" to Shape(28, 2, 128),
        "qwen2.5-3b" to Shape(36, 2, 128),
        "lfm2.5-1.2b" to Shape(6, 8, 64),
        "lfm2.5-2.6b" to Shape(8, 8, 64),
        "smollm2-135m" to Shape(30, 3, 64),
        "smollm2-360m" to Shape(32, 5, 64),
        "llama-3.2-1b" to Shape(16, 8, 64),
        "llama-3.2-3b" to Shape(28, 8, 128),
        "gemma-3-1b" to Shape(4, 1, 256),
        "lfm3-1.7b" to Shape(6, 4, 128),
        "phi-4-mini" to Shape(32, 8, 128),
    )

    /**
     * The runtime and the app around a loaded model, and what a model keeps beside its cache:
     * 0.19 to 0.25 GB measured before any model; LFM2.5-1.2B at 32k measured 0.14 GB above the
     * arithmetic with 0.2 here, so 0.3, erring high.
     */
    const val RUNTIME_BYTES = 300L * 1024 * 1024

    private const val FLOAT_BYTES = 4L

    /**
     * How the cache stores its values. The float cache is what every export has built until
     * now. The int8 cache (an export whose name carries the `q8kv` tag, made with ExecuTorch's
     * `quantize_kv_cache`) keeps one byte per value and, per token and head, a scale and a
     * zero point, taken here as two floats. The KV study (ExecuPack, 2026-12) measured
     * Qwen3-1.7B at 32k with peak resident memory of 3.3 GiB on the int8 cache against 8.2 on
     * the float one; these figures give about 3.3 for the int8 file, which is the check on the
     * per-token overhead.
     */
    enum class KvCache(private val valueBytes: Long, private val perTokenHeadBytes: Long) {
        FLOAT32(FLOAT_BYTES, 0L),
        INT8(1L, 2 * FLOAT_BYTES),
        ;

        /** Bytes per token and head, for K and V together, of a head of [headDim] values. */
        fun bytesPerTokenHead(headDim: Int): Long = 2L * (headDim * valueBytes + perTokenHeadBytes)
    }

    private val KV_TAG = Regex("(^|[-_])(q8kv|f32kv|f16kv)(?=[-_.]|$)", RegexOption.IGNORE_CASE)

    /** The shape for a model named [name] (a repository, a source model or an install id), or null. */
    fun shapeFor(name: String): Shape? {
        // Other publishers write smollm2_135m where we write smollm2-135m.
        val normal = name.substringAfterLast('/').lowercase().replace('_', '-').replace(KV_TAG, "$1").trimStart { !it.isLetterOrDigit() }
        return SHAPES.entries.filter { normal.startsWith(it.key) }.maxByOrNull { it.key.length }?.value
    }

    /** The cache a build named [name] holds: int8 when its name carries the `q8kv` tag, else float. */
    fun kvCacheFor(name: String): KvCache = if (Regex("(^|[-_])q8kv(?=[-_.]|$)", RegexOption.IGNORE_CASE).containsMatchIn(name.substringAfterLast('/'))) {
        KvCache.INT8
    } else {
        KvCache.FLOAT32
    }

    /** The cache width a name states outright (`q8kv` or `f32kv`), or null when it states none. */
    fun kvCacheTag(name: String): KvCache? {
        val tag = KV_TAG.find(name.substringAfterLast('/'))?.groupValues?.get(2)?.lowercase()
        return when (tag) {
            "q8kv" -> KvCache.INT8
            "f32kv" -> KvCache.FLOAT32
            else -> null
        }
    }

    /** Bytes of KV cache for [window] tokens: K and V, every attention layer, head and dimension. */
    fun cacheBytes(shape: Shape, window: Int, kv: KvCache = KvCache.FLOAT32): Long =
        shape.attentionLayers * shape.kvHeads * kv.bytesPerTokenHead(shape.headDim) * window

    /**
     * Bytes in memory once a CPU or GPU build of [name] with a [window]-token window and
     * [fileBytes] of weights is loaded, or null when the window or the shape is not known.
     */
    fun needBytes(name: String, window: Int?, fileBytes: Long, kv: KvCache = kvCacheFor(name)): Long? {
        val shape = shapeFor(name) ?: return null
        if (window == null || window <= 0) return null
        return fileBytes + cacheBytes(shape, window, kv) + RUNTIME_BYTES
    }

    /**
     * What [entry] takes once loaded, by its build: a MediaTek build from its runner's own
     * numbers, a Qualcomm build not at all (its cache is the NPU's), anything else from its
     * source model's shape. Null when unknown.
     */
    fun needFor(entry: ModelEntry): Long? {
        val npu = entry.files.npu
        return when {
            npu != null -> NpuMemory.needBytes(npu.runnerOptions, entry.sizeBytes)
            entry.backend == QNN_BACKEND -> null
            isShared(entry.id) -> sharedBytes(entry.sizeBytes)
            else -> {
                // The shape comes from the source model when there is one, but the cache width is a property
                // of the build, and only the build's own id carries its tag: a source of "meta-llama/Llama-3.2-1B"
                // says nothing about whether this file holds an int8 cache.
                // An explicit tag on the build's own id wins, so an f32kv build sourced from a q8kv repository is
                // not undercounted; the source's tag is a fallback for an id that states nothing.
                val kv = kvCacheTag(entry.id) ?: kvCacheTag(entry.source ?: "") ?: KvCache.FLOAT32
                needBytes(entry.source ?: entry.id, entry.contextLength, entry.sizeBytes, kv)
                    ?: needBytes(entry.id, entry.contextLength, entry.sizeBytes, kv)
            }
        }
    }

    /** A shared build of [fileBytes]: its conversations take memory as they grow, from what the models leave; only the least is counted at load. */
    fun sharedBytes(fileBytes: Long): Long = fileBytes + RUNTIME_BYTES + LEAST_PAGES

    /** Whether a build named [id] keeps no conversation of its own (`…-shared-…`, see [SharedSession]). */
    fun isShared(id: String): Boolean = Regex("(^|[-_])shared(?=[-_.]|$)", RegexOption.IGNORE_CASE).containsMatchIn(id)

    /** Memory for conversations there always is, however large the models: a server without it could answer nobody. */
    const val LEAST_PAGES = 128L * 1024 * 1024

    private const val QNN_BACKEND = "qnn"

    /**
     * How a need compares with what a phone can spare. Only [WONT_FIT] is refused; [RISKY] and
     * [TIGHT] load, and say what that may cost.
     */
    enum class Fit { COMFORTABLE, TIGHT, RISKY, WONT_FIT }

    /**
     * Against [totalBytes] of memory, of which Android lets a foreground app use about two
     * thirds before it starts closing others (OpenWeights' measure), and [availableBytes] free
     * now. More than all of it can never be held.
     */
    fun fit(needBytes: Long, totalBytes: Long, availableBytes: Long): Fit {
        val usable = usableBytes(totalBytes)
        return when {
            needBytes > totalBytes -> Fit.WONT_FIT
            needBytes > usable -> Fit.RISKY
            needBytes > usable * TIGHT_SHARE || needBytes > availableBytes -> Fit.TIGHT
            else -> Fit.COMFORTABLE
        }
    }

    /** What the models in memory may take together on a phone with [totalBytes]: about two thirds of it. */
    fun usableBytes(totalBytes: Long): Long = (totalBytes * USABLE_SHARE).toLong()

    private const val USABLE_SHARE = 0.65
    private const val TIGHT_SHARE = 0.8
}
