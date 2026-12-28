package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.engine.JobRecord
import org.experimentalmachines.execuserve.host.Usage
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.FormatStyle
import java.time.temporal.ChronoUnit
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow

/** How far back the Requests screen looks, and how that is cut into bars: whole hours or days, as the clock has them. */
internal enum class Period(val words: Int, private val slots: Int, private val unit: ChronoUnit) {
    DAY(R.string.period_day, 24, ChronoUnit.HOURS),
    WEEK(R.string.period_week, 7, ChronoUnit.DAYS),

    /** All of it: the history keeps 30 days. */
    MONTH(R.string.period_month, 30, ChronoUnit.DAYS),
    ;

    fun starts(now: ZonedDateTime): List<ZonedDateTime> = now.truncatedTo(unit).let { last -> (slots - 1 downTo 0).map { last.minus(it.toLong(), unit) } }

    fun label(start: ZonedDateTime): String = start.format(
        if (unit == ChronoUnit.HOURS) DateTimeFormatter.ofLocalizedTime(FormatStyle.SHORT) else DateTimeFormatter.ofPattern(DAY_PATTERN),
    )

    private companion object {
        const val DAY_PATTERN = "EEE d MMM"
    }
}

/** What the four figures measure; the chosen one is what the chart shows over time. */
internal enum class Measure(val words: Int) {
    REQUESTS(R.string.measure_requests),
    FIRST_TOKEN(R.string.measure_first_token),
    WRITING(R.string.measure_writing),
    REUSED(R.string.measure_reused),
}

/**
 * The period at a glance: four figures, the chosen one over time, and which clients the phone
 * worked for. Everything is worked out from [runs], which the filters above have narrowed.
 */
@Composable
internal fun Dashboard(runs: List<JobRecord>, period: Period, starts: List<ZonedDateTime>, oneClient: Boolean) {
    var measure by rememberSaveable { mutableStateOf(Measure.REQUESTS) }
    val all = remember(runs) { Usage(runs) }
    val slots = remember(runs, starts) { Usage.over(runs, starts.map { it.toInstant().toEpochMilli() }) }
    val clients = remember(runs) { Usage.byClient(runs) }
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.gap)) {
        // Two by two; one under another once large text would cut the figures short.
        Measure.entries.chunked(if (largeText()) 1 else 2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
                row.forEach { Tile(it, all, it == measure, { measure = it }, Modifier.weight(1f)) }
            }
        }
        OverTime(measure, slots, starts.map(period::label), period)
        if (clients.size > 1 && !oneClient) Clients(clients)
    }
}

@Composable
private fun Tile(measure: Measure, usage: Usage, selected: Boolean, onSelect: () -> Unit, modifier: Modifier) {
    val shape = RoundedCornerShape(12.dp)
    val edge = if (selected) BorderStroke(2.dp, MaterialTheme.colorScheme.primary) else BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    Figure(
        stringResource(measure.words),
        valueOf(measure, usage),
        listOf(
            when (measure) {
                Measure.REQUESTS -> stringResource(R.string.measure_requests_note, Format.count(usage.notCompleted))
                Measure.FIRST_TOKEN, Measure.WRITING -> stringResource(R.string.measure_typical)
                Measure.REUSED -> stringResource(R.string.measure_reused_note)
            },
        ),
        modifier.clip(
            shape,
        ).border(edge, shape).selectable(selected, role = Role.RadioButton, onClick = onSelect).padding(horizontal = 12.dp, vertical = 10.dp),
    )
}

@Composable
private fun valueOf(measure: Measure, usage: Usage): String = when (measure) {
    Measure.REQUESTS -> Format.count(usage.runs.size)
    Measure.FIRST_TOKEN -> usage.firstTokenMs?.let(Format::duration)
    Measure.WRITING -> usage.decodeTokensPerSecond?.let { stringResource(R.string.fig_rate, Format.rate(it)) }
    Measure.REUSED -> usage.cachedShare?.let { Format.percent((it * SHARE_STEPS).toLong(), SHARE_STEPS) }
} ?: stringResource(R.string.host_rate_none)

/** The chosen measure, a bar for each hour or day. A tap on a bar says what it holds. */
@Composable
private fun OverTime(measure: Measure, slots: List<Usage>, labels: List<String>, period: Period) {
    var picked by remember(measure, period) { mutableStateOf<Int?>(null) }
    val colors = chartColors()
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    val bars = slots.map { barOf(measure, it) }
    val top = if (measure == Measure.REUSED) 1.0 else roundUp(bars.maxOf { it.sum() })
    val words = slots.indices.map { slotWords(measure, labels[it], slots[it]) }
    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
        Text(
            picked?.let { words[it] }
                ?: stringResource(if (period == Period.DAY) R.string.chart_by_hour else R.string.chart_by_day, stringResource(measure.words)),
            style = MaterialTheme.typography.labelLarge,
        )
        if (measure == Measure.REQUESTS) {
            Row(horizontalArrangement = Arrangement.spacedBy(Dimens.gutter)) {
                Key(colors.prompt, stringResource(R.string.outcome_done))
                Key(colors.notCompleted, stringResource(R.string.chart_not_completed))
            }
        }
        Text(axisWords(measure, top), style = MaterialTheme.typography.labelSmall, color = muted)
        Bars(bars, listOf(colors.prompt, colors.notCompleted), top, picked, words.joinToString("; ")) { picked = if (picked == it) null else it }
        Row {
            Text(labels.first(), Modifier.weight(1f), style = MaterialTheme.typography.labelSmall, color = muted)
            Text(labels.last(), style = MaterialTheme.typography.labelSmall, color = muted)
        }
    }
}

/** A slot's bar: its parts from the bottom up. */
private fun barOf(measure: Measure, slot: Usage): List<Double> = when (measure) {
    Measure.REQUESTS -> listOf(slot.completed.toDouble(), slot.notCompleted.toDouble())
    Measure.FIRST_TOKEN -> listOf(slot.firstTokenMs?.toDouble() ?: 0.0)
    Measure.WRITING -> listOf(slot.decodeTokensPerSecond ?: 0.0)
    Measure.REUSED -> listOf(slot.cachedShare ?: 0.0)
}

@Composable
private fun axisWords(measure: Measure, top: Double): String = when (measure) {
    Measure.REQUESTS -> Format.count(top)
    Measure.FIRST_TOKEN -> Format.duration(top.toLong())
    Measure.WRITING -> stringResource(R.string.fig_rate, Format.rate(top))
    Measure.REUSED -> Format.percent(1, 1)
}

@Composable
private fun slotWords(measure: Measure, label: String, slot: Usage): String = when {
    slot.runs.isEmpty() -> stringResource(R.string.chart_slot_none, label)
    measure == Measure.REQUESTS -> stringResource(R.string.chart_slot_requests, label, Format.count(slot.completed), Format.count(slot.notCompleted))
    else -> stringResource(R.string.chart_slot, label, valueOf(measure, slot))
}

/** A colour and what it stands for. */
@Composable
internal fun Key(color: Color, words: String) {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(color))
        Text(words, style = MaterialTheme.typography.bodySmall)
    }
}

/** Stacked bars from zero to [top], with a line at the top and half way. Read aloud as [description]. */
@Composable
private fun Bars(bars: List<List<Double>>, colors: List<Color>, top: Double, picked: Int?, description: String, onPick: (Int) -> Unit) {
    val grid = MaterialTheme.colorScheme.outlineVariant
    Canvas(
        Modifier.fillMaxWidth().height(120.dp).semantics { contentDescription = description }.pointerInput(bars.size) {
            detectTapGestures { onPick((it.x * bars.size / size.width).toInt().coerceIn(bars.indices)) }
        },
    ) {
        listOf(0f, size.height / 2, size.height).forEach { y -> drawLine(grid, Offset(0f, y), Offset(size.width, y), 1.dp.toPx()) }
        val slot = size.width / bars.size
        val gap = 2.dp.toPx()
        val width = (slot - gap).coerceAtMost(28.dp.toPx())
        val round = CornerRadius(minOf(4.dp.toPx(), width / 2))
        bars.forEachIndexed { index, parts ->
            val left = slot * index + (slot - width) / 2
            var bottom = size.height
            val last = parts.indexOfLast { it > 0 }
            parts.forEachIndexed { part, value ->
                if (value <= 0) return@forEachIndexed
                // Something is never drawn as nothing: one failure among hundreds keeps a sliver.
                val height = (value / top * size.height).toFloat().coerceAtLeast(gap)
                val corner = if (part == last) round else CornerRadius.Zero
                val shape = Path().apply {
                    addRoundRect(RoundRect(Rect(Offset(left, bottom - height), Size(width, height)), topLeft = corner, topRight = corner))
                }
                drawPath(shape, colors[part], alpha = if (picked == null || picked == index) 1f else UNPICKED)
                bottom -= height + gap
            }
        }
    }
}

/** Who the phone worked for, longest first: what a key's phone time limit would be set from. */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Clients(clients: List<Pair<String, Usage>>) {
    val longest = clients.first().second.laneMs.coerceAtLeast(1)
    val color = chartColors().prompt
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.row)) {
        Text(stringResource(R.string.clients_title), Modifier.padding(top = Dimens.row), style = MaterialTheme.typography.labelLarge)
        clients.take(CLIENTS_SHOWN).forEach { (name, usage) ->
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                // Side by side, or the figures under the name once large text would squeeze it to a sliver.
                FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, maxItemsInEachRow = if (largeText()) 1 else 2) {
                    Text(
                        clientName(name),
                        if (largeText()) Modifier else Modifier.weight(1f).padding(end = Dimens.row),
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        stringResource(
                            R.string.clients_share,
                            Format.span(usage.laneMs),
                            pluralStringResource(R.plurals.requests, usage.runs.size, Format.count(usage.runs.size)),
                        ),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Box(
                    Modifier.fillMaxWidth(
                        (usage.laneMs / longest.toFloat()).coerceAtLeast(SLIVER),
                    ).height(6.dp).clip(RoundedCornerShape(3.dp)).background(color),
                )
            }
        }
        val more = clients.size - CLIENTS_SHOWN
        if (more > 0) {
            Text(
                pluralStringResource(R.plurals.clients_more, more, more),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/** The next round number up, near enough that the bars still fill the chart: 205 gives 250, not 500. */
internal fun roundUp(value: Double): Double {
    if (value <= 0) return 1.0
    val unit = 10.0.pow(floor(log10(value)))
    return ROUND.first { it >= ceil(value / unit * PRECISION) / PRECISION } * unit
}

private val ROUND = listOf(1.0, 1.5, 2.0, 2.5, 3.0, 4.0, 5.0, 6.0, 8.0, 10.0)
private const val PRECISION = 1e6
private const val SHARE_STEPS = 1_000L
private const val UNPICKED = 0.35f
private const val CLIENTS_SHOWN = 5
private const val SLIVER = 0.01f
