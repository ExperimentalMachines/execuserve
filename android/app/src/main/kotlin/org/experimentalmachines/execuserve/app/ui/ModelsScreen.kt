package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.models.CatalogRepo
import org.experimentalmachines.execuserve.app.models.DownloadState
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.catalog.BuildName
import org.experimentalmachines.execuserve.catalog.CatalogVariant
import org.experimentalmachines.execuserve.catalog.HfCatalog
import org.experimentalmachines.execuserve.catalog.Labs
import org.experimentalmachines.execuserve.catalog.Recommended
import org.experimentalmachines.execuserve.catalog.runtimeMismatch
import org.experimentalmachines.execuserve.catalog.weightBits
import org.experimentalmachines.execuserve.engine.EngineStatus
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.ModelMemory
import org.experimentalmachines.execuserve.executorch.ExecuTorchRuntime
import org.experimentalmachines.execuserve.host.ConsoleChat

@Composable
fun ModelsScreen(model: MainViewModel, padding: PaddingValues, wide: Boolean, openHosting: () -> Unit) {
    val installed by model.installed.collectAsState()
    val problems by model.problems.collectAsState()
    val downloads by model.downloads.collectAsState()
    val settings by model.settings.collectAsState()
    val status by model.status.collectAsState()
    val catalog by model.catalog.collectAsState()
    val gpu by model.gpuUsable.collectAsState()
    val npu by model.npuUsable.collectAsState()
    var deleting by remember { mutableStateOf<ModelEntry?>(null) }
    var search by rememberSaveable(stateSaver = Search.Saver) { mutableStateOf(Search()) }
    val names = remember(installed) { BuildName.of(installed.map { it.id }) }
    val phone = LocalContext.current.let { context -> remember { phoneMemory(context) } }

    // The catalog is what this screen is for until something is installed: it loads on its own.
    LaunchedEffect(Unit) { if (catalog == CatalogState.Idle) model.loadCatalog() }

    // Files pushed with adb while the app was away appear on return, with no button to press.
    val resumes = resumeCount()
    LaunchedEffect(resumes) { model.rescan() }

    val active = downloads.values.filter { it.active || it.phase == DownloadState.Phase.FAILED }

    val runnable = remember(catalog, gpu, npu) {
        // Collected, so a GPU refusal recorded since the catalog loaded takes this
        // phone's GPU builds off the screen without a reload (codex QA).
        (catalog as? CatalogState.Loaded)?.repos.orEmpty()
            .map { repo -> repo.copy(variants = repo.variants.filter { model.runnableHere(it, gpu, npu) }) }
            .filter { it.variants.isNotEmpty() }
    }
    // Only the processors something here runs on, and only once there is a choice between them.
    val processors = remember(runnable, installed) {
        (runnable.flatMap { it.variants }.map { it.backend } + installed.map { it.backend ?: HfCatalog.BACKEND }).distinct().sorted()
    }
    val listed = installed.filter {
        search.takes(memoryNeed(it), it.backend, phone, names.getValue(it.id).model, buildWords(it, names), it.lab?.let(Labs::displayName), it.id)
    }
    val offered = runnable.mapNotNull { search.within(it, phone) }

    // What is on the device, then what could be: the catalog beside it when there is room.
    val main: LazyListScope.() -> Unit = {
        item(key = "search") { SearchPanel(search, processors) { search = it } }
        item(key = "installed") {
            Panel(
                stringResource(R.string.models_on_phone),
                trailing = {
                    Text(
                        pluralStringResource(R.plurals.models_installed, installed.size, installed.size),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                },
            ) {
                InstalledList(listed, installed, names, search.on, status, { deleting = it }, openHosting, model)
            }
        }
        if (problems.isNotEmpty()) {
            item(key = "problems") {
                Panel(stringResource(R.string.models_not_usable), tone = LocalTones.current.attention) {
                    problems.forEach { (path, problem) ->
                        Text(path.substringAfterLast("/models/"), style = Mono)
                        Text(problem, style = MaterialTheme.typography.bodySmall)
                    }
                }
            }
        }
        if (active.isNotEmpty()) {
            item(key = "downloads") {
                Panel(stringResource(R.string.models_downloading)) {
                    active.forEachIndexed { index, download ->
                        if (index > 0) Divider()
                        DownloadRow(download, onCancel = { model.cancelDownload(download.id) })
                    }
                }
            }
        }
        item(key = "computer") {
            Panel {
                Expandable(stringResource(R.string.models_computer), stringResource(R.string.models_computer_note)) {
                    CopyRow("tools/execuserve --model path/to/Model.pte", label = stringResource(R.string.models_computer_cli))
                }
            }
        }
    }
    val side: LazyListScope.() -> Unit = {
        when (val state = catalog) {
            CatalogState.Idle -> item(key = "browse") {
                Panel(stringResource(R.string.catalog_title)) {
                    Text(
                        stringResource(R.string.catalog_source),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    InkButton(stringResource(R.string.catalog_browse), onClick = { model.loadCatalog() })
                }
            }
            CatalogState.Loading -> item(key = "loading") { Panel { LinearProgressIndicator(Modifier.fillMaxWidth()) } }
            is CatalogState.Failed -> item(key = "failed") {
                Panel(stringResource(R.string.catalog_unreachable_title), tone = LocalTones.current.failed) {
                    Text(state.message, style = MaterialTheme.typography.bodyMedium)
                    OutlineButton(stringResource(R.string.action_retry), onClick = { model.loadCatalog() })
                }
            }
            is CatalogState.Loaded -> loadedCatalog(model, runnable, offered, search.on, installed, downloads)
        }
    }
    PanelColumns(wide, padding, main = main, side = side)

    deleting?.let { entry ->
        val freed = remember(entry) { model.bytesFreedBy(entry) }
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text(stringResource(R.string.delete_title, inlineName(entry.id, installed))) },
            text = { Text(stringResource(R.string.delete_body, Format.bytes(freed))) },
            confirmButton = {
                Action(stringResource(R.string.action_delete), onClick = {
                    model.delete(entry)
                    deleting = null
                }, destructive = true)
            },
            dismissButton = { Action(stringResource(R.string.action_cancel), onClick = { deleting = null }) },
        )
    }
}

/** What narrows the library: words, builds this phone holds with room to spare, and a processor. */
private data class Search(val query: String = "", val fits: Boolean = false, val backend: String? = null) {
    val on: Boolean get() = query.isNotBlank() || fits || backend != null

    fun takes(need: Long?, backend: String?, phone: PhoneMemory?, vararg words: String?): Boolean {
        val runsOn = backend ?: HfCatalog.BACKEND
        // A build with no figure is not promised to fit; a Qualcomm NPU build keeps its cache in the NPU's own memory.
        val fitsHere = runsOn == HfCatalog.QNN || need != null && phone != null && need <= ModelMemory.usableBytes(phone.totalBytes)
        return (this.backend == null || this.backend == runsOn) && (!fits || fitsHere) && found(query, *words)
    }

    /** The variants of [repo] this takes, or null for none. */
    @Composable
    fun within(repo: CatalogRepo, phone: PhoneMemory?): CatalogRepo? = repo.copy(
        variants = repo.variants.filter {
            takes(memoryNeed(it), it.backend, phone, repo.repo, buildWords(it), it.lab?.let(Labs::displayName), it.installId)
        },
    ).takeIf { it.variants.isNotEmpty() }

    companion object {
        val Saver = listSaver<Search, Any?>({ listOf(it.query, it.fits, it.backend) }, { Search(it[0] as String, it[1] as Boolean, it[2] as String?) })
    }
}

/** The installed models a search left, a model's several builds under one line until opened. */
@Composable
private fun InstalledList(
    listed: List<ModelEntry>,
    installed: List<ModelEntry>,
    names: Map<String, BuildName>,
    searching: Boolean,
    status: EngineStatus?,
    onDelete: (ModelEntry) -> Unit,
    openHosting: () -> Unit,
    model: MainViewModel,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    when {
        installed.isEmpty() -> Text(stringResource(R.string.models_none), style = MaterialTheme.typography.bodyMedium, color = muted)
        listed.isEmpty() -> Text(stringResource(R.string.search_none), style = MaterialTheme.typography.bodyMedium, color = muted)
        else -> Text(stringResource(R.string.models_memory_on_hosting), style = MaterialTheme.typography.bodySmall, color = muted)
    }
    listed.byModelAndWindow().groupBy { names.getValue(it.id).model }.forEach { (name, builds) ->
        key(name) {
            // What a search found is in the open.
            if (builds.size > 1 && !searching) {
                Divider()
                Expandable(name, groupWords(builds, status), leading = { LabMark(model, builds.first().lab, 32.dp) }, strong = true) {
                    builds.forEach { InstalledRow(it, buildWords(it, names), false, status, { onDelete(it) }, openHosting, model) }
                }
            } else {
                builds.forEach { InstalledRow(it, name, true, status, { onDelete(it) }, openHosting, model, buildWords(it, names)) }
            }
        }
    }
}

/** One search over what is installed and what the catalog offers. */
@Composable
private fun SearchPanel(search: Search, processors: List<String>, onSearch: (Search) -> Unit) {
    Column {
        SearchField(search.query, { onSearch(search.copy(query = it)) })
        FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
            FilterChip(search.fits, { onSearch(search.copy(fits = !search.fits)) }, { Text(stringResource(R.string.search_fits)) }, colors = chipColors())
            if (processors.size > 1) {
                processors.forEach { backend ->
                    val on = search.backend == backend
                    FilterChip(on, { onSearch(search.copy(backend = if (on) null else backend)) }, { Text(shortProcessor(backend)) }, colors = chipColors())
                }
            }
        }
    }
}

/** "8 builds · 7.0 GB · 1 in memory". */
@Composable
private fun groupWords(builds: List<ModelEntry>, status: EngineStatus?): String {
    val loaded = builds.count { entry -> status?.resident?.any { it.id == entry.id } == true }
    return listOfNotNull(
        pluralStringResource(R.plurals.builds, builds.size, builds.size),
        stringResource(R.string.host_model_disk, Format.bytes(builds.sumOf { it.sizeBytes })),
        if (loaded > 0) stringResource(R.string.models_group_loaded, loaded) else null,
    ).joinToString(" · ")
}

/**
 * One installed build: what it is, where it came from, and deleting it. Its memory (loading,
 * unloading, loading when hosting starts) is managed on Hosting, in one place. [alone], it is
 * headed by its model's name and picture; under its model's own line, by what sets it apart.
 */
@Composable
private fun InstalledRow(
    entry: ModelEntry,
    title: String,
    alone: Boolean,
    status: EngineStatus?,
    onDelete: () -> Unit,
    onHosting: () -> Unit,
    model: MainViewModel,
    build: String? = null,
) = key(entry.id) {
    val tones = LocalTones.current
    val loaded = status?.resident?.any { it.id == entry.id } == true
    val broken = status?.broken?.get(entry.id)
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    var details by rememberSaveable { mutableStateOf(false) }
    Column {
        Divider()
        Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
                if (alone) LabMark(model, entry.lab, 32.dp)
                Text(breakable(title.ifEmpty { entry.id }), Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
                // A state is a light and a word, as everywhere else.
                if (loaded) {
                    Dot(tones.good.color, 8.dp)
                    Text(stringResource(R.string.host_in_memory), style = MaterialTheme.typography.labelLarge, color = tones.good.color)
                }
            }
            Text(
                listOfNotNull(build?.takeIf { it.isNotEmpty() }, stringResource(R.string.host_model_disk, Format.bytes(entry.sizeBytes))).joinToString(" · "),
                style = MaterialTheme.typography.bodySmall,
                color = muted,
            )
            MemoryNeed(memoryNeed(entry), qualcomm = entry.backend == HfCatalog.QNN)
            if (broken != null) {
                Text(stringResource(R.string.model_did_not_load, broken), color = tones.failed.color, style = MaterialTheme.typography.bodySmall)
            }
            // The template is named only when there is none: that is a limit a client meets.
            if (!ConsoleChat.canChat(entry)) Text(stringResource(R.string.model_raw), style = MaterialTheme.typography.bodySmall, color = tones.attention.color)
            // Pulled left by a text button's own padding, so the labels line up with the text above.
            // Wraps rather than squeezes at large text on a narrow phone.
            FlowRow(Modifier.offset(x = -ACTION_INSET)) {
                Action(stringResource(if (broken != null) R.string.models_resolve_on_hosting else R.string.models_use_on_hosting), onClick = onHosting)
                Action(stringResource(if (details) R.string.host_hide_details else R.string.host_details), onClick = { details = !details })
                Action(stringResource(R.string.action_delete), onClick = onDelete, destructive = true)
            }
            if (details) {
                // Only what the row above does not say, the id first: it is what an app sends.
                CopyRow(entry.id, label = stringResource(R.string.host_model_id))
                Line(stringResource(R.string.model_source), entry.source ?: stringResource(R.string.model_from_computer))
                Line(stringResource(R.string.model_processor), processorLabel(entry.backend ?: BuildName.of(entry.id).backend))
                entry.quantization?.let { Line(stringResource(R.string.model_weights), it) }
                if (entry.installedAtMs > 0) Line(stringResource(R.string.model_installed_on), Format.dateTime(entry.installedAtMs))
            }
        }
    }
}

@Composable
private fun DownloadRow(download: DownloadState, onCancel: () -> Unit) {
    val tones = LocalTones.current
    val failed = download.phase == DownloadState.Phase.FAILED
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(download.id, style = Mono, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    if (failed) {
                        download.error ?: stringResource(R.string.phase_failed)
                    } else {
                        stringResource(download.phase.words) + ", " +
                            stringResource(R.string.download_progress, Format.bytes(download.bytes), Format.bytes(download.total))
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = if (failed) tones.failed.color else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!failed) Action(stringResource(R.string.action_cancel), onClick = onCancel)
        }
        if (!failed) {
            val fraction = if (download.total > 0) (download.bytes.toFloat() / download.total).coerceIn(0f, 1f) else 0f
            LinearProgressIndicator(progress = {
                fraction
            }, modifier = Modifier.fillMaxWidth(), color = tones.working.color, trackColor = tones.working.container)
        }
    }
}

/** The loaded catalog: the builds to start with, then every repository [offered] that this phone can run. */
private fun LazyListScope.loadedCatalog(
    model: MainViewModel,
    runnable: List<CatalogRepo>,
    offered: List<CatalogRepo>,
    searching: Boolean,
    installed: List<ModelEntry>,
    downloads: Map<String, DownloadState>,
) {
    val picks = Recommended.from(runnable.flatMap { it.variants })
    // Until every pick is installed: then the list has done its job. A search is for something else.
    if (!searching && picks.any { (_, variant) -> installed.none { it.id == variant.installId } }) {
        item(key = "recommended") { RecommendedPanel(model, picks, installed, downloads) }
    }
    item(key = "catalog-title") {
        Column(Modifier.padding(top = Dimens.row, start = 4.dp, end = 4.dp)) {
            PanelTitle(stringResource(R.string.catalog_title))
            Text(
                stringResource(R.string.catalog_source),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    if (offered.isEmpty()) {
        item(key = "catalog-none") {
            Text(stringResource(R.string.search_none), Modifier.padding(horizontal = 4.dp), style = MaterialTheme.typography.bodyMedium)
        }
    }
    items(offered, key = { "r-" + it.repo }) { repo ->
        RepoPanel(model, repo, installed, downloads, model::download)
    }
}

/** The builds to start with, by name and why, each with its own Get. */
@Composable
private fun RecommendedPanel(
    model: MainViewModel,
    picks: List<Pair<Recommended.Pick, CatalogVariant>>,
    installed: List<ModelEntry>,
    downloads: Map<String, DownloadState>,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Panel(stringResource(R.string.catalog_recommended)) {
        Text(stringResource(R.string.catalog_recommended_note), style = MaterialTheme.typography.bodySmall, color = muted)
        picks.forEach { (pick, variant) ->
            Divider()
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
                LabMark(model, variant.lab, 32.dp)
                Column(Modifier.weight(1f)) {
                    Text(pick.name, style = MaterialTheme.typography.titleSmall)
                    Text(stringResource(reasonWords(pick.reason)), style = MaterialTheme.typography.bodySmall, color = muted)
                }
            }
            VariantRow(buildWords(variant), variant, installed.any { it.id == variant.installId }, downloads[variant.installId], model::download)
        }
    }
}

private fun reasonWords(reason: Recommended.Reason): Int = when (reason) {
    Recommended.Reason.QUICK -> R.string.recommended_quick
    Recommended.Reason.STRONGER -> R.string.recommended_stronger
    Recommended.Reason.COMPACT -> R.string.recommended_compact
    Recommended.Reason.THINKS -> R.string.recommended_thinks
}

/** A repository, one line until opened. */
@Composable
private fun RepoPanel(
    model: MainViewModel,
    repo: CatalogRepo,
    installed: List<ModelEntry>,
    downloads: Map<String, DownloadState>,
    onGet: (CatalogVariant) -> Unit,
) {
    val name = repo.repo.substringAfter('/').removeSuffix("-ExecuTorch")
    val have = repo.variants.count { v -> installed.any { it.id == v.installId } }
    val smallest = repo.variants.minOfOrNull { it.installBytes } ?: 0
    val lab = repo.variants.firstNotNullOfOrNull { it.lab }
    val variants = pluralStringResource(R.plurals.catalog_variants, repo.variants.size, repo.variants.size, Format.bytes(smallest))
    val line = listOfNotNull(
        lab?.let(Labs::displayName),
        variants,
        if (have > 0) pluralStringResource(R.plurals.models_installed, have, have) else null,
    ).joinToString(", ")
    Panel {
        Expandable(name, line, leading = { LabMark(model, lab, 32.dp) }, strong = true) {
            // What a set of builds shares is its heading, so a row says only what sets it apart.
            // The CPU's come first: they run on every phone.
            repo.variants.sortedBy { it.backend != HfCatalog.BACKEND }.groupBy { kindWords(it) }.forEach { (kind, variants) ->
                Text(kind, Modifier.padding(top = Dimens.row).semantics { heading() }, style = MaterialTheme.typography.titleSmall)
                variants.forEachIndexed { index, variant ->
                    if (index > 0) Divider()
                    val window = variant.context?.let { stringResource(R.string.host_model_context, Format.window(it)) }
                    val anyWindow = if (ModelMemory.isShared(variant.installId)) stringResource(R.string.build_any_context) else null
                    VariantRow(
                        window ?: anyWindow ?: variant.installId,
                        variant,
                        installed.any {
                            it.id == variant.installId
                        },
                        downloads[variant.installId],
                        onGet,
                    )
                }
            }
        }
    }
}

@Composable
private fun VariantRow(title: String, variant: CatalogVariant, installed: Boolean, download: DownloadState?, onGet: (CatalogVariant) -> Unit) {
    val tones = LocalTones.current
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(R.string.catalog_download_size, Format.bytes(variant.installBytes)),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            // What it takes to run, not to download: decided before the gigabytes move.
            val need = memoryNeed(variant)
            MemoryNeed(need, qualcomm = variant.backend == HfCatalog.QNN)
            // The exporter's own warning only where this app has no figure of its own: two
            // memory warnings on one row said the same thing twice.
            if (need == null && variant.fitsPhoneBudget == false) {
                Text(stringResource(R.string.catalog_over_budget), style = MaterialTheme.typography.bodySmall, color = tones.attention.color)
            }
            // An export outside what this runtime is promised to load may load and misbehave;
            // say so before the download. Files from the previous minor release are covered.
            variant.runtimeVersion?.takeIf { runtimeMismatch(it, ExecuTorchRuntime.VERSION) }?.let {
                Text(
                    stringResource(R.string.catalog_runtime, it, ExecuTorchRuntime.VERSION),
                    style = MaterialTheme.typography.bodySmall,
                    color = tones.attention.color,
                )
            }
        }
        when {
            download?.active == true -> Text(Format.percent(download.bytes, download.total), style = MaterialTheme.typography.labelLarge)
            installed -> Pill(stringResource(R.string.catalog_installed), tones.good)
            else -> OutlineButton(stringResource(R.string.catalog_get), onClick = { onGet(variant) })
        }
    }
}

/** What the builds of one kind share: "CPU · 4-bit weights". Each kind is a separate download. */
@Composable
private fun kindWords(variant: CatalogVariant): String = listOfNotNull(
    shortProcessor(variant.backend),
    weightBits(variant.quantization)?.let { stringResource(R.string.build_weights, it) },
    if (ModelMemory.isShared(variant.installId)) stringResource(R.string.build_shared) else null,
    BuildName.of(variant.installId).eightBitCache?.let { stringResource(if (it) R.string.build_cache_8 else R.string.build_cache_32) },
).joinToString(" · ")

/** What sets a catalog build apart from the others of its model. */
@Composable
private fun buildWords(variant: CatalogVariant): String = BuildName.of(variant.installId).let { buildWords(it, variant.context ?: it.window, variant.backend) }

/** Which processor runs a build of [backend]; installs that predate the record are CPU builds. */
@Composable
internal fun processorLabel(backend: String?): String = stringResource(
    when (backend) {
        HfCatalog.VULKAN -> R.string.processor_gpu
        HfCatalog.QNN -> R.string.processor_npu_qualcomm
        HfCatalog.NEUROPILOT -> R.string.processor_npu_mediatek
        else -> R.string.processor_cpu
    },
)
