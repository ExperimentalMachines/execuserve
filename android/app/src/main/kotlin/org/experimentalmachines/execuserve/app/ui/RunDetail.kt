package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.engine.Discrepancy
import org.experimentalmachines.execuserve.engine.JobRecord
import org.experimentalmachines.execuserve.engine.Metrics
import org.experimentalmachines.execuserve.host.Heat

/**
 * One request in three questions: where its time went, where its tokens came from, and where
 * the request itself came from. The bar and the rows under it share their colours, so each
 * stretch of the bar has its figure.
 */
@Composable
internal fun RunDetail(run: JobRecord) {
    Column(Modifier.padding(bottom = Dimens.gap), verticalArrangement = Arrangement.spacedBy(Dimens.gutter)) {
        WhereTimeWent(run)
        if (run.promptTokens > 0) WhereTokensCameFrom(run)
        WhereItCameFrom(run)
        Checks(run)
    }
}

private class Stretch(val label: String, val ms: Long, val color: Color, val detail: String? = null)

@Composable
private fun WhereTimeWent(run: JobRecord) {
    val colors = chartColors()
    val neutral = MaterialTheme.colorScheme.outline

    @Composable
    fun tokens(count: Int, rate: Double) = if (count > 0 &&
        rate > 0
    ) {
        stringResource(R.string.detail_tokens_at, Format.count(count), Format.rate(rate))
    } else {
        null
    }
    val known = run.queueMs + run.loadMs + run.prefillMs + run.decodeMs
    val stretches = listOf(
        Stretch(stringResource(R.string.phase_queue), run.queueMs, neutral),
        Stretch(stringResource(R.string.phase_load), run.loadMs, colors.load),
        Stretch(stringResource(R.string.phase_prompt), run.prefillMs, colors.prompt, tokens(run.promptTokens - run.cachedTokens, run.prefillTokensPerSecond)),
        Stretch(stringResource(R.string.phase_writing), run.decodeMs, colors.writing, tokens(run.completionTokens, run.decodeTokensPerSecond)),
        // Only when it is worth a line: the work around the runtime's own calls.
        Stretch(
            stringResource(R.string.phase_other),
            (run.totalMs - known).takeIf {
                it > run.totalMs / OTHER_SHARE
            } ?: 0,
            MaterialTheme.colorScheme.outlineVariant,
        ),
    ).filter { it.ms > 0 }
    Group(stringResource(R.string.detail_time, Format.duration(run.totalMs))) {
        // A stretch too short to see has its row below, not a gap in the bar.
        val drawn = stretches.filter { it.ms * BAR_STEPS >= run.totalMs }
        if (drawn.isNotEmpty()) {
            Row(Modifier.fillMaxWidth().height(12.dp).clip(RoundedCornerShape(4.dp)), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
                drawn.forEach { Box(Modifier.weight(it.ms.toFloat()).fillMaxHeight().background(it.color)) }
            }
        }
        stretches.forEach { Entry(it.label, Format.duration(it.ms), it.detail, it.color) }
        if (run.firstTokenMs > 0) Said(stringResource(R.string.detail_first_token, Format.duration(run.firstTokenMs)))
    }
}

@Composable
private fun WhereTokensCameFrom(run: JobRecord) = Group(stringResource(R.string.detail_tokens)) {
    // What was reused and what was read add up to the prompt, so that is how they are set out.
    Entry(stringResource(R.string.detail_prompt), Format.count(run.promptTokens))
    if (run.cachedTokens > 0) {
        Entry(stringResource(R.string.detail_reused), Format.count(run.cachedTokens), stringResource(R.string.detail_reused_note), under = true)
        Entry(stringResource(R.string.detail_read), Format.count(run.promptTokens - run.cachedTokens), under = true)
    }
    Entry(stringResource(R.string.detail_reply), Format.count(run.completionTokens))
    if (run.estimatedPromptTokens > 0) Said(stringResource(R.string.check_estimated, Format.count(run.estimatedPromptTokens), Format.count(run.promptTokens)))
}

@Composable
private fun WhereItCameFrom(run: JobRecord) = Group(stringResource(R.string.detail_origin)) {
    Line(stringResource(R.string.detail_client), clientName(run.client))
    if (run.api.isNotEmpty()) {
        Line("API", stringResource(R.string.run_api, run.api, stringResource(if (run.stream) R.string.run_streamed else R.string.run_whole)))
    }
    Line(
        stringResource(R.string.fig_device),
        listOfNotNull(
            run.threads?.let { pluralStringResource(R.plurals.run_threads, it, it) },
            stringResource(Heat.of(run.thermal).words),
            run.batteryPercent?.let { stringResource(if (run.charging) R.string.fig_battery_charging else R.string.fig_battery, it) },
        ).joinToString(", "),
    )
    // Selectable: an id is looked up in a client's own log.
    SelectionContainer {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Line(stringResource(R.string.host_model_id), run.model, mono = true)
            Line(stringResource(R.string.detail_id), run.id, mono = true)
        }
    }
}

/** What the run's own figures say about each other, when they disagree. */
@Composable
private fun Checks(run: JobRecord) = remember(run) { Metrics.discrepancies(run) }.forEach { check ->
    Said(
        stringResource(
            when (check) {
                Discrepancy.DECODE_CLOCKS -> R.string.check_decode_clocks
                Discrepancy.PHASES_EXCEED_FIRST_TOKEN -> R.string.check_phases
                Discrepancy.FIRST_TOKEN_AFTER_END -> R.string.check_first_token
                Discrepancy.CACHE_EXCEEDS_PROMPT -> R.string.check_cache
            },
        ),
        LocalTones.current.attention.color,
    )
}

@Composable
private fun Group(title: String, content: @Composable () -> Unit) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(title, style = MaterialTheme.typography.labelLarge)
        content()
    }
}

/** A name and its figure at the far edge, with the colour it has in the bar; [under] sets it below the row it is part of. */
@Composable
private fun Entry(label: String, value: String, detail: String? = null, color: Color? = null, under: Boolean = false) {
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
        if (color != null) Box(Modifier.size(10.dp).clip(RoundedCornerShape(2.dp)).background(color))
        if (under) Spacer(Modifier.size(10.dp))
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = if (under) muted else Color.Unspecified)
            if (detail != null) Text(detail, style = MaterialTheme.typography.bodySmall, color = muted)
        }
        Text(
            value,
            style = MaterialTheme.typography.bodySmall,
            fontWeight = if (under) null else FontWeight.Medium,
            color = if (under) muted else Color.Unspecified,
        )
    }
}

@Composable
private fun Said(text: String, color: Color = MaterialTheme.colorScheme.onSurfaceVariant) {
    Text(text, style = MaterialTheme.typography.bodySmall, color = color)
}

/** The rest of the time gets a row from this fraction of the total up: a twentieth. */
private const val OTHER_SHARE = 20

/** The bar shows a stretch from one part in this many. */
private const val BAR_STEPS = 200
