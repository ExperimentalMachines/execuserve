package org.experimentalmachines.execuserve.app.ui

import android.app.ActivityManager
import android.content.Context
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.catalog.CatalogVariant
import org.experimentalmachines.execuserve.catalog.HfCatalog
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.ModelMemory
import org.experimentalmachines.execuserve.engine.NpuMemory
import org.experimentalmachines.execuserve.engine.ResidentInfo

/**
 * The memory a model takes once loaded, the figure that decides whether it runs, shown
 * wherever a model is chosen: in the catalog before the download, and on every installed
 * model. Its file size is what it costs to download, not to run (ModelMemory, NpuMemory).
 * Qualcomm NPU builds get none: their cache lives in the NPU's own memory, unmeasured here.
 */
fun memoryNeed(entry: ModelEntry): Long? = ModelMemory.needFor(entry)

fun memoryNeed(variant: CatalogVariant): Long? = when {
    variant.npu != null -> variant.npu?.let { NpuMemory.needBytes(it.runner, variant.installBytes) }
    variant.backend == HfCatalog.QNN -> null
    ModelMemory.isShared(variant.installId) -> ModelMemory.sharedBytes(variant.sizeBytes)
    else -> listOf(variant.installId, variant.repo).firstNotNullOfOrNull { ModelMemory.needBytes(it, variant.context, variant.sizeBytes) }
}

/** This phone's memory in all and free now, from Android. */
data class PhoneMemory(val totalBytes: Long, val availableBytes: Long)

fun phoneMemory(context: Context): PhoneMemory? = context.getSystemService(ActivityManager::class.java)?.let { manager ->
    ActivityManager.MemoryInfo().also(manager::getMemoryInfo).let { PhoneMemory(it.totalMem, it.availMem) }
}

/** "Needs 1.1 GB of memory" and, when it does not sit comfortably, what that means here. */
@Composable
fun MemoryNeed(need: Long?, qualcomm: Boolean = false) {
    // Always a line: a model with no figure says why, rather than leaving the reader to wonder
    // whether memory was forgotten.
    if (need == null) {
        Text(
            stringResource(if (qualcomm) R.string.memory_npu else R.string.memory_unknown),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        return
    }
    val context = LocalContext.current
    val phone = remember { phoneMemory(context) }
    val tones = LocalTones.current
    val fit = phone?.let { ModelMemory.fit(need, it.totalBytes, it.availableBytes) } ?: ModelMemory.Fit.COMFORTABLE
    Text(
        stringResource(R.string.memory_needs, Format.bytes(need)),
        style = MaterialTheme.typography.bodySmall,
        color = if (fit == ModelMemory.Fit.COMFORTABLE) MaterialTheme.colorScheme.onSurfaceVariant else tones.attention.color,
    )
    when (fit) {
        ModelMemory.Fit.TIGHT -> Text(stringResource(R.string.memory_tight), style = MaterialTheme.typography.bodySmall, color = tones.attention.color)
        ModelMemory.Fit.RISKY -> Text(stringResource(R.string.memory_risky), style = MaterialTheme.typography.bodySmall, color = tones.attention.color)
        ModelMemory.Fit.WONT_FIT -> Text(
            stringResource(R.string.memory_wont_fit, Format.bytes(phone?.totalBytes ?: 0)),
            style = MaterialTheme.typography.bodySmall,
            color = tones.failed.color,
        )
        ModelMemory.Fit.COMFORTABLE -> Unit
    }
}

/**
 * The model asking for [entry] would unload now, as the engine decides it: the least recently
 * used while the count is at [limit] or the models together would not fit [budget]; null when
 * it is in memory already or nothing needs to go. A prediction: another app can change it.
 */
fun evictedBy(entry: ModelEntry, resident: List<ResidentInfo>, installed: List<ModelEntry>, limit: (String) -> Int, budget: Long?): ResidentInfo? {
    if (resident.isEmpty() || resident.any { it.id == entry.id }) return null
    val needs = resident.map { r -> installed.firstOrNull { it.id == r.id }?.let(ModelMemory::needFor) } + ModelMemory.needFor(entry)
    val overBudget = budget != null && (needs.any { it == null } || needs.sumOf { it ?: 0 } > budget)
    // Where fewer of a kind may stay, only that kind counts, and one of it goes.
    val sameKind = resident.filter { limit(it.id) <= limit(entry.id) }
    return (if (sameKind.size >= limit(entry.id)) sameKind else resident.takeIf { overBudget })?.minByOrNull { it.lastUsedMs }
}

/** What the engine may keep in memory at once on this phone: two thirds of it. */
@Composable
fun memoryBudget(): Long? {
    val context = LocalContext.current
    return remember { phoneMemory(context)?.totalBytes?.let(ModelMemory::usableBytes) }
}
