package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.catalog.BuildName
import org.experimentalmachines.execuserve.engine.EngineStatus
import org.experimentalmachines.execuserve.engine.JobRecord
import org.experimentalmachines.execuserve.engine.LaneState
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.engine.RunningJob
import org.experimentalmachines.execuserve.host.Benchmark
import org.experimentalmachines.execuserve.host.Mood
import org.experimentalmachines.execuserve.host.Outcome
import java.time.ZonedDateTime

/**
 * What the server has been doing: the last day, week or month in figures and over time, then
 * every request in it, the one running first, then the most recent, a page at a time.
 */
@Composable
fun RunsScreen(model: MainViewModel, padding: PaddingValues, wide: Boolean) {
    val runs by model.runs.collectAsState()
    val installed by model.installed.collectAsState()
    var period by rememberSaveable { mutableStateOf(Period.WEEK) }
    // A build's id, or a model's name for every build of it.
    var filter by rememberSaveable { mutableStateOf<String?>(null) }
    var client by rememberSaveable { mutableStateOf<String?>(null) }
    // A page at a time: the history keeps thousands, and a look at the latest draws only those.
    var limit by rememberSaveable(filter, client, period) { mutableIntStateOf(PAGE) }
    var clearing by remember { mutableStateOf(false) }
    val resumes = resumeCount()
    val starts = remember(runs, period, resumes) { period.starts(ZonedDateTime.now()) }
    val names = remember(runs) { BuildName.of(runs.map { it.model }.toSet()) }
    val inPeriod = remember(runs, starts) {
        val from = starts.first().toInstant().toEpochMilli()
        runs.filter { it.api != Benchmark.API && it.finishedAtMs >= from }
    }
    val shown = remember(inPeriod, filter, client) {
        inPeriod.filter { picked(it.model, names.getValue(it.model), filter) && client in setOf(null, it.client) }
    }
    val page = remember(shown, limit) { shown.take(limit) }
    val status by model.status.collectAsState()
    val running = status?.jobs.orEmpty().filter { picked(it.model, BuildName.of(it.model), filter) && client in setOf(null, it.client) }

    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.TopCenter) {
        LazyColumn(Modifier.fillMaxSize().then(if (wide) Modifier.widthIn(max = WIDE_LIST) else Modifier), contentPadding = padding) {
            if (runs.isNotEmpty()) {
                item(key = "dashboard") {
                    Panel(modifier = Modifier.padding(bottom = Dimens.gap)) {
                        Segments(Period.entries.map { it to stringResource(it.words) }, period) { period = it }
                        Filters(inPeriod, names, filter, client, { filter = it }, { client = it })
                        Dashboard(shown, period, starts, oneClient = client != null)
                    }
                }
            }
            item(key = "head") {
                RunsHead(count = shown.size, any = runs.isNotEmpty(), empty = shown.isEmpty() && running.isEmpty(), onExport = {
                    model.exportRuns()
                }, onClear = {
                    clearing =
                        true
                })
            }
            // Those running are requests like the rest: first in the list, where they stay once finished.
            items(running, key = { "running " + it.id }) { job ->
                PanelPart { RunningRow(job, status, installed) { model.cancelJob(job.id) } }
            }
            // Each request is its own item, drawn as it scrolls in, inside one continuous card.
            items(page, key = { it.id }) { run ->
                PanelPart {
                    RunRow(run, names.getValue(run.model))
                }
            }
            item(key = "foot") {
                RunsFoot(more = shown.size - page.size) { limit += PAGE }
            }
        }
    }

    if (clearing) {
        AlertDialog(
            onDismissRequest = { clearing = false },
            title = { Text(stringResource(R.string.runs_clear_title)) },
            text = { Text(stringResource(R.string.runs_clear_body)) },
            confirmButton = {
                Action(stringResource(R.string.runs_clear), onClick = {
                    model.clearHistory()
                    clearing = false
                }, destructive = true)
            },
            dismissButton = { Action(stringResource(R.string.action_cancel), onClick = { clearing = false }) },
        )
    }
}

/** Whether the model filter, a build's id or a model's name, takes this build. */
private fun picked(id: String, name: BuildName, filter: String?): Boolean = filter == null || filter == id || filter == name.model

/** The list's title, its count and actions, or that there is nothing yet. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunsHead(count: Int, any: Boolean, empty: Boolean, onExport: () -> Unit, onClear: () -> Unit) {
    PanelPart(top = true) {
        Column(Modifier.padding(top = Dimens.gutter), verticalArrangement = Arrangement.spacedBy(Dimens.row)) {
            // The count alone on its line and the actions under it: side by side they left the
            // count a letter a line on a small phone with large text.
            PanelTitle(pluralStringResource(R.plurals.runs_count, count, Format.count(count)))
            if (any) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
                    Action(stringResource(R.string.runs_export), onClick = onExport)
                    Action(stringResource(R.string.runs_clear), onClick = onClear, destructive = true)
                }
            }
            if (empty) {
                Text(
                    stringResource(if (any) R.string.runs_none_match else R.string.runs_none),
                    Modifier.padding(bottom = Dimens.row),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

/** Show more, while there is more, and where the history is kept. */
@Composable
private fun RunsFoot(more: Int, onMore: () -> Unit) {
    PanelPart(bottom = true) {
        Column(Modifier.padding(bottom = Dimens.gutter), verticalArrangement = Arrangement.spacedBy(Dimens.row)) {
            if (more > 0) {
                Divider()
                Action(stringResource(R.string.runs_show_more, Format.count(minOf(more, PAGE)), Format.count(more)), onClick = onMore)
            }
            Expandable(stringResource(R.string.runs_kept_title)) {
                Text(stringResource(R.string.runs_kept), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}

/** Which model and which client: two buttons, each opening a list with what it holds. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Filters(
    runs: List<JobRecord>,
    names: Map<String, BuildName>,
    filter: String?,
    client: String?,
    onFilter: (String?) -> Unit,
    onClient: (String?) -> Unit,
) {
    var picking by remember { mutableStateOf<Int?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
        PickButton(
            names[filter]?.let {
                inlineBuild(it)
            } ?: filter ?: stringResource(R.string.runs_all),
            filter != null,
        ) { picking = R.string.runs_filter_model }
        PickButton(client?.let { clientName(it) } ?: stringResource(R.string.runs_all_clients), client != null) { picking = R.string.runs_filter_client }
    }
    @Composable
    fun count(n: Int) = pluralStringResource(R.plurals.requests, n, Format.count(n))
    when (picking) {
        R.string.runs_filter_model -> PickSheet(
            stringResource(R.string.runs_filter_model),
            buildList {
                add(Pick(null, stringResource(R.string.runs_all), count(runs.size)))
                runs.groupBy { names.getValue(it.model).model }.entries.sortedByDescending { it.value.size }.forEach { (name, its) ->
                    val builds = its.groupBy { it.model }.entries.sortedByDescending { it.value.size }
                    // One build is the model itself; several are the model, then each of them under it.
                    if (builds.size == 1) {
                        add(
                            Pick(
                                builds.single().key,
                                name,
                                listOf(buildWords(names.getValue(builds.single().key)), count(its.size)).filter {
                                    it.isNotEmpty()
                                }.joinToString(" · "),
                            ),
                        )
                    } else {
                        add(Pick(name, name, listOf(pluralStringResource(R.plurals.builds, builds.size, builds.size), count(its.size)).joinToString(" · ")))
                        builds.forEach { (id, runs) -> add(Pick(id, buildWords(names.getValue(id)).ifEmpty { id }, count(runs.size), under = name)) }
                    }
                }
            },
            filter,
            onPick = onFilter,
            onDismiss = { picking = null },
        )
        R.string.runs_filter_client -> PickSheet(
            stringResource(R.string.runs_filter_client),
            listOf(Pick(null, stringResource(R.string.runs_all_clients), count(runs.size))) +
                runs.groupBy { it.client }.entries.sortedByDescending { it.value.size }.map { (name, its) -> Pick(name, clientName(name), count(its.size)) },
            client,
            onPick = onClient,
            onDismiss = { picking = null },
        )
    }
}

@Composable
private fun inlineBuild(name: BuildName): String = listOf(name.model, buildWords(name)).filter { it.isNotEmpty() }.joinToString(" · ")

/** What a filter is set to, and that it opens. */
@Composable
private fun PickButton(label: String, chosen: Boolean, onClick: () -> Unit) {
    FilterChip(
        selected = chosen,
        onClick = onClick,
        label = { Text(label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        trailingIcon = { Chevron(false, 18.dp) },
        colors = chipColors(),
    )
}

/** One choice of a [PickSheet]; [under] names the choice it is a part of. */
private class Pick(val value: String?, val title: String, val detail: String, val under: String? = null)

/** A list to choose one thing from, with a search once it is longer than a look takes. */
@Composable
private fun PickSheet(title: String, picks: List<Pick>, selected: String?, onPick: (String?) -> Unit, onDismiss: () -> Unit) {
    var query by remember { mutableStateOf("") }
    ActionsSheet(onDismiss) {
        Text(title, Modifier.padding(horizontal = 20.dp, vertical = 4.dp), style = MaterialTheme.typography.titleLarge)
        if (picks.size > SEARCH_FROM) SearchField(query, { query = it }, Modifier.padding(horizontal = 20.dp, vertical = 8.dp))
        val hits = picks.filter { found(query, it.title, it.detail, it.value, it.under) }
        // With what it is a part of, or a build would be listed without its model's name.
        picks.filter { pick -> pick in hits || hits.any { it.under != null && it.under == pick.value } }.forEach { pick ->
            Row(
                Modifier.fillMaxWidth().heightIn(min = Dimens.touch)
                    .selectable(pick.value == selected, role = Role.RadioButton) {
                        onPick(pick.value)
                        onDismiss()
                    }
                    .padding(start = if (pick.under != null) 40.dp else 20.dp, end = 20.dp, top = 6.dp, bottom = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Dimens.gap),
            ) {
                Column(Modifier.weight(1f)) {
                    Text(pick.title, style = if (pick.under != null) MaterialTheme.typography.bodyMedium else MaterialTheme.typography.titleSmall)
                    Text(pick.detail, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (pick.value == selected) Icon(Icons.Rounded.Check, contentDescription = null, modifier = Modifier.size(20.dp))
            }
        }
    }
}

/**
 * A slice of one [Panel] split across lazy items: the same surface and side padding, rounded
 * only at the [top] of the first slice and the [bottom] of the last.
 */
@Composable
private fun PanelPart(top: Boolean = false, bottom: Boolean = false, content: @Composable () -> Unit) {
    val corner = Dimens.corner
    Surface(
        Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(
            topStart = if (top) corner else 0.dp,
            topEnd = if (top) corner else 0.dp,
            bottomStart = if (bottom) corner else 0.dp,
            bottomEnd = if (bottom) corner else 0.dp,
        ),
        color = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
    ) {
        Box(Modifier.padding(horizontal = Dimens.gutter)) { content() }
    }
}

/** One request: which model, how it ended and for whom at a glance; where its time went on a tap. */
@Composable
private fun RunRow(run: JobRecord, name: BuildName) {
    var open by rememberSaveable(run.id) { mutableStateOf(false) }
    val outcome = Outcome.of(run)
    Column {
        Divider()
        RunSummary(
            name,
            Format.duration(run.totalMs),
            LocalTones.current.of(outcome.mood).color,
            stringResource(outcome.words),
            listOf(clientName(run.client), remember(run.finishedAtMs) { Format.dateTime(run.finishedAtMs) }),
            Modifier.clickable { open = !open },
        ) { Chevron(open, 18.dp) }
        if (open) RunDetail(run)
    }
}

/** The request running now: what it is doing, for how long, how many wait behind it, and Cancel. */
@Composable
private fun RunningRow(job: RunningJob, status: EngineStatus?, installed: List<ModelEntry>, onCancel: () -> Unit) {
    var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
    LaunchedEffect(job.id) {
        while (true) {
            now = System.currentTimeMillis()
            delay(TICK_MS)
        }
    }
    val words = when {
        status?.lane == LaneState.LOADING -> R.string.now_loading
        // Its own phase: others may be writing while this one is still being read.
        job.firstTokenAtMs == 0L -> R.string.now_reading
        else -> R.string.now_writing
    }
    val waiting = status?.queued ?: 0
    Column {
        Divider()
        RunSummary(
            BuildName.of(installed.map { it.id }.toSet() + job.model).getValue(job.model),
            // Whole seconds: tenths would flicker.
            Format.span((now - job.startedAtMs).coerceAtLeast(0)),
            LocalTones.current.of(Mood.WORKING).color,
            stringResource(words),
            listOfNotNull(clientName(job.client), if (waiting > 0) pluralStringResource(R.plurals.now_waiting, waiting, waiting) else null),
        ) { Action(stringResource(R.string.action_cancel), onCancel) }
    }
}

/** The lines every request has: its model and time, its build, then its state in colour and [facts]. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun RunSummary(
    name: BuildName,
    time: String,
    tone: Color,
    state: String,
    facts: List<String>,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit,
) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Column(Modifier.fillMaxWidth().then(modifier).padding(vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
            Text(name.model, Modifier.weight(1f), style = MaterialTheme.typography.titleSmall)
            Text(time, style = MaterialTheme.typography.bodyMedium)
            trailing()
        }
        val build = buildWords(name)
        if (build.isNotEmpty()) Text(build, style = MaterialTheme.typography.bodySmall, color = muted)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), itemVerticalAlignment = Alignment.CenterVertically) {
            Dot(tone, 8.dp)
            Text(state, style = MaterialTheme.typography.labelMedium, color = tone)
            facts.forEach { Text(it, style = MaterialTheme.typography.bodySmall, color = muted) }
        }
    }
}

private const val PAGE = 25
private val WIDE_LIST = 760.dp
private const val SEARCH_FROM = 8
private const val TICK_MS = 1_000L
