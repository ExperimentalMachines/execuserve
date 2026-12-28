package org.experimentalmachines.execuserve.catalog

/**
 * The chat-template family a file or repository name belongs to, spelled the way
 * `PromptTemplates.forModel` reads it back. Longer names first: `qwen3.5` contains `qwen3`.
 */
object Families {
    private val ORDER = listOf(
        "qwen35" to "qwen3.5",
        "qwen3" to "qwen3",
        "qwen25" to "qwen2.5",
        "smollm2" to "smollm2",
        "smollm3" to "smollm3",
        "llama32" to "llama3.2",
        "phi4mini" to "phi4-mini",
        "gemma3" to "gemma3",
        "lfm25" to "lfm2.5",
    )

    fun detect(name: String): String? {
        val normalized = name.lowercase().filter { it.isLetterOrDigit() }
        return ORDER.firstOrNull { (token, _) -> token in normalized }?.second
    }
}

/**
 * Model ids, and the short aliases a client may use instead.
 *
 * `Qwen3-1.7B-8da4w-gptq-2k.pte` is installed as `qwen3-1.7b-8da4w-gptq-2k` and answers to
 * `qwen3-1.7b` as long as no other installed model claims that name too.
 */
object ModelIds {
    // Where the build's own description starts in an export's name. QNN names give their graph
    // mode (hybrid, kv) where others give a quantization, so qwen3-1.7b-qnn-hybrid-4k reads as
    // qwen3-1.7b-qnn, as the Vulkan and MediaTek builds read as -vulkan and -neuropilot.
    private val QUANT_START = Regex("-(8da4w|4w|8w|a16w\\d+|fp32|fp16|bf16|q4|int4|int8|hybrid|kv)(-|$)")

    fun idFor(fileStem: String): String = fileStem.lowercase()
        .map { if (it.isLetterOrDigit() || it == '.' || it == '-' || it == '_') it else '-' }
        .joinToString("")
        .trim('-', '.')
        .ifEmpty { "model" }

    // The width of the KV cache, which some exports state before their quantization.
    private val CACHE_TAG = Regex("-(q8kv|f32kv|f16kv)$")

    /**
     * Shorter names for [id], the closest first: `qwen3-1.7b-q8kv-8da4w-gptq-4k` answers to
     * `qwen3-1.7b-q8kv`, and to `qwen3-1.7b` when no build without the tag is installed.
     */
    fun aliasesFor(id: String): Set<String> {
        val base = QUANT_START.find(id)?.let { id.substring(0, it.range.first) }
        return setOfNotNull(base, base?.replace(CACHE_TAG, "")).filterTo(mutableSetOf()) { it.isNotEmpty() }
    }
}

/**
 * The lab behind a model: the Hugging Face organisation that released the weights, whose
 * picture the catalog shows beside it. Read from the export's source model; an export made
 * from one of our own derivatives (an abliterated copy, say) is credited to the lab of the
 * family it descends from, which is the lineage a person is asking about.
 */
object Labs {
    private val BY_FAMILY = mapOf(
        "qwen3.5" to "Qwen",
        "qwen3" to "Qwen",
        "qwen2.5" to "Qwen",
        "smollm2" to "HuggingFaceTB",
        "smollm3" to "HuggingFaceTB",
        "llama3.2" to "meta-llama",
        "phi4-mini" to "microsoft",
        "gemma3" to "google",
        "lfm2.5" to "LiquidAI",
    )

    /** How each lab is known, where its Hub name is not how people say it. */
    private val NAMES = mapOf(
        "HuggingFaceTB" to "Hugging Face",
        "meta-llama" to "Meta",
        "LiquidAI" to "Liquid AI",
        "microsoft" to "Microsoft",
        "google" to "Google",
    )

    fun of(sourceModel: String?, family: String?): String? {
        val owner = sourceModel?.substringBefore('/', "")
            ?.takeIf { it.isNotEmpty() && !it.equals(HfCatalog.ORG, ignoreCase = true) }
        return owner ?: family?.let(BY_FAMILY::get)
    }

    fun displayName(lab: String): String = NAMES[lab] ?: lab

    /** The Hub's answer to "what is this organisation's picture": `{"avatarUrl": ...}`. */
    fun avatarApi(lab: String) = HfCatalog.avatarUrl(lab)
}

/**
 * Derivatives with their refusals removed (Heretic and other abliterated copies), known by the
 * names they are published under: the Hub has no tag for them.
 */
object Uncensored {
    private val MARKERS = listOf("heretic", "abliterat", "uncensor")

    fun isUncensored(repo: String): Boolean = repo.lowercase().let { id -> MARKERS.any { it in id } }
}
