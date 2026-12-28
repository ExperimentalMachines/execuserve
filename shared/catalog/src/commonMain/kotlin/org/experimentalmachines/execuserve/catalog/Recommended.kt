package org.experimentalmachines.execuserve.catalog

/**
 * The builds to start with, first on the Library before the whole catalog: each a CPU
 * (XNNPACK) build, which runs on any phone, at the window that suits the model. All four keep
 * the KV cache in 8 bits, which holds less memory and writes faster the fuller the window. Qwen3
 * 1.7B is the one of them whose 8-bit file strayed further from the original model than our
 * limit; it is here by the maintainer's choice (2026-12-29).
 * Measured: https://experimentalmachines.org/experiments/kv-cache-apps/
 */
object Recommended {
    /** Why each one is on the list, for the line under its name. */
    enum class Reason { QUICK, STRONGER, COMPACT, THINKS }

    data class Pick(val repo: String, val path: String, val name: String, val reason: Reason)

    val picks = listOf(
        Pick(
            "${HfCatalog.ORG}/LFM2.5-1.2B-Instruct-q8kv-ExecuTorch",
            "xnnpack/LFM2.5-1.2B-Instruct-q8kv-8da4w-gptq-32k.pte",
            "LFM2.5 1.2B Instruct",
            Reason.QUICK,
        ),
        Pick("${HfCatalog.ORG}/LFM2.5-2.6B-q8kv-ExecuTorch", "xnnpack/LFM2.5-2.6B-q8kv-8da4w-gptq-32k.pte", "LFM2.5 2.6B", Reason.STRONGER),
        Pick(
            "${HfCatalog.ORG}/Llama-3.2-1B-Instruct-q8kv-ExecuTorch",
            "xnnpack/Llama-3.2-1B-Instruct-q8kv-8da4w-gptq-32k.pte",
            "Llama 3.2 1B Instruct",
            Reason.COMPACT,
        ),
        Pick("${HfCatalog.ORG}/Qwen3-1.7B-q8kv-ExecuTorch", "xnnpack/Qwen3-1.7B-q8kv-8da4w-gptq-4k.pte", "Qwen3 1.7B", Reason.THINKS),
    )

    /** The picks the loaded catalog offers, in list order, each with its variant. */
    fun from(variants: List<CatalogVariant>): List<Pair<Pick, CatalogVariant>> =
        picks.mapNotNull { pick -> variants.firstOrNull { it.repo == pick.repo && it.path == pick.path }?.let { pick to it } }
}
