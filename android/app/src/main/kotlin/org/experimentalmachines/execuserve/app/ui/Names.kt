package org.experimentalmachines.execuserve.app.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.catalog.BuildName
import org.experimentalmachines.execuserve.catalog.HfCatalog
import org.experimentalmachines.execuserve.engine.ModelEntry

/**
 * What sets a build of a model apart, for the line under its name: "32k-token context · 8-bit
 * cache". A processor is named when it is not the CPU, which nearly every build runs on.
 */
@Composable
internal fun buildWords(name: BuildName, window: Int? = name.window, backend: String? = name.backend): String = listOfNotNull(
    if (backend == null || backend == HfCatalog.BACKEND) null else shortProcessor(backend),
    window?.let { stringResource(R.string.host_model_context, Format.window(it)) },
    if (name.shared) stringResource(R.string.build_shared) else null,
    name.eightBitCache?.let { stringResource(if (it) R.string.build_cache_8 else R.string.build_cache_32) },
    name.rest,
).joinToString(" · ")

/** [buildWords] for an installed model, whose manifest knows more than its name does. */
@Composable
internal fun buildWords(entry: ModelEntry, names: Map<String, BuildName>): String =
    names.getValue(entry.id).let { buildWords(it, entry.contextLength ?: it.window, entry.backend ?: it.backend) }

/** A model inside a sentence: its name, and which build only when another of [installed] has that name too. */
@Composable
internal fun inlineName(id: String, installed: List<ModelEntry>): String {
    val names = BuildName.of(installed.map { it.id }.toSet() + id)
    val name = names.getValue(id)
    if (names.values.count { it.model == name.model } == 1) return name.model
    val build = installed.firstOrNull { it.id == id }?.let { buildWords(it, names) } ?: buildWords(name)
    return if (build.isEmpty()) name.model else stringResource(R.string.build_inline, name.model, build)
}

/** By model, then by window from the smallest: as text, 16k comes before 2k. */
internal fun List<ModelEntry>.byModelAndWindow(): List<ModelEntry> = sortedWith(compareBy({ BuildName.of(it.id).model }, { it.contextLength }, { it.id }))

/** Whether every word of [query] is in one of [texts]: "gemma 32k" finds a gemma build with a 32k window. */
internal fun found(query: String, vararg texts: String?): Boolean {
    val all = texts.filterNotNull().joinToString(" ").lowercase()
    return query.lowercase().split(' ').all { it in all }
}

@Composable
internal fun SearchField(query: String, onQuery: (String) -> Unit, modifier: Modifier = Modifier) {
    OutlinedTextField(
        query,
        onQuery,
        modifier.fillMaxWidth(),
        placeholder = { Text(stringResource(R.string.search_models)) },
        leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null) },
        trailingIcon = {
            if (query.isNotEmpty()) {
                IconButton(onClick = {
                    onQuery("")
                }) { Icon(Icons.Rounded.Close, contentDescription = stringResource(R.string.search_clear)) }
            }
        },
        singleLine = true,
    )
}
