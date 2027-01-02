package org.experimentalmachines.execuserve.catalog

import org.experimentalmachines.execuserve.engine.ModelMemory

/**
 * An export's id read as a person would say it: `gemma-3-1b-it-q8kv-8da4w-gptq-32k` is the
 * model `gemma-3-1b-it`, built with a 32k window and an 8-bit cache. The screens show [model]
 * as the name and the rest as a line under it, so eight builds of one model read as that.
 *
 * @property window the context window in tokens, when the name says it.
 * @property eightBitCache whether the KV cache holds 8-bit values; null when the name does not say.
 * @property backend [HfCatalog.VULKAN], [HfCatalog.QNN] or [HfCatalog.NEUROPILOT]; null for a CPU build.
 * @property shared whether one file serves many requests together, at any window.
 * @property rest the id's own words for the build, only where it would otherwise read like another one.
 */
data class BuildName(
    val model: String,
    val window: Int?,
    val eightBitCache: Boolean?,
    val backend: String?,
    val rest: String? = null,
    val shared: Boolean = false,
) {
    companion object {
        // Where an id stops naming the model and starts describing the build.
        private val TRAIT = Regex(
            "[-_](shared|q8kv|f32kv|8da4w|8da8w|4w|8w|a16w\\d+|fp32|fp16|bf16|q4|int4|int8|gptq|hybrid|kv|xnnpack|vulkan|qnn|neuropilot|\\d+k)(?=[-_]|$)",
        )
        private val WINDOW = Regex("[-_](\\d+)k$")
        private const val TOKENS_PER_K = 1024

        /** How an install id names each backend that is not the CPU's. */
        private val BACKENDS = mapOf("vulkan" to HfCatalog.VULKAN, "qnn" to HfCatalog.QNN, "neuropilot" to HfCatalog.NEUROPILOT)

        fun of(id: String): BuildName {
            val start = TRAIT.find(id)?.range?.first?.takeIf { it > 0 } ?: id.length
            val build = id.substring(start)
            return BuildName(
                model = id.substring(0, start),
                window = WINDOW.find(build)?.groupValues?.get(1)?.toIntOrNull()?.times(TOKENS_PER_K),
                eightBitCache = if ("q8kv" in build) {
                    true
                } else if ("f32kv" in build) {
                    false
                } else {
                    null
                },
                backend = BACKENDS.entries.firstOrNull { it.key in build }?.value,
                shared = ModelMemory.isShared(build),
            )
        }

        /** Each of [ids] by name, no two of them alike. */
        fun of(ids: Collection<String>): Map<String, BuildName> {
            val names = ids.associateWith(::of)
            val alike = names.values.groupingBy { it }.eachCount()
            return names.mapValues { (id, name) ->
                if (alike.getValue(name) == 1) name else name.copy(rest = id.removePrefix(name.model).trim('-', '_'))
            }
        }
    }
}

private val WEIGHT_BITS = Regex("\\d+da(\\d+)w|a\\d+w(\\d+)|^fp(\\d+)")

/** Bits per weight, from an exporter's own words for a [quantization]; null when they do not say. */
fun weightBits(quantization: String?): Int? =
    quantization?.let { WEIGHT_BITS.find(it.lowercase()) }?.groupValues?.drop(1)?.firstNotNullOfOrNull { it.toIntOrNull() }
