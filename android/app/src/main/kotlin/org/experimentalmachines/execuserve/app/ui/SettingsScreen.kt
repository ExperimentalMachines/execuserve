package org.experimentalmachines.execuserve.app.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.selection.toggleable
import androidx.compose.material3.Checkbox
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.core.net.toUri
import kotlinx.coroutines.delay
import org.experimentalmachines.execuserve.app.BuildConfig
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.engine.ModelEntry
import org.experimentalmachines.execuserve.executorch.ExecuTorchRuntime
import org.experimentalmachines.execuserve.host.CONSOLE_KEY
import org.experimentalmachines.execuserve.host.Choices
import org.experimentalmachines.execuserve.host.ServeHost
import org.experimentalmachines.execuserve.host.ThemeMode
import org.experimentalmachines.execuserve.host.ThinkingDefault
import org.experimentalmachines.execuserve.host.WakePolicy
import org.experimentalmachines.execuserve.server.ApiKey
import org.experimentalmachines.execuserve.server.KeyPermissions

@Composable
fun SettingsScreen(model: MainViewModel, padding: PaddingValues, wide: Boolean) {
    val settings by model.settings.collectAsState()
    val server by model.server.collectAsState()
    val keys by model.keys.collectAsState()
    val installed by model.installed.collectAsState()
    val current = settings ?: return
    val running = server as? ServeHost.State.Running
    val tones = LocalTones.current
    val update = model::update

    // Who can connect and what is served on the left; how the server behaves on the right.
    val main: LazyListScope.() -> Unit = {
        if (running != null && current.needsRestartFrom(running.settings)) {
            item(key = "restart") {
                Panel(stringResource(R.string.settings_restart_title), tone = tones.attention) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
                        Text(stringResource(R.string.settings_restart_needed), Modifier.weight(1f), style = MaterialTheme.typography.bodyMedium)
                        OutlineButton(stringResource(R.string.action_restart), model::restart)
                    }
                }
            }
        }

        item(key = "connection") {
            Panel(stringResource(R.string.settings_connection)) {
                // Who may connect is chosen on Hosting, beside the address it changes.
                Text(
                    stringResource(R.string.settings_connection_note),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                NumberRow(
                    stringResource(R.string.settings_port),
                    stringResource(R.string.settings_port_note),
                    value = current.port,
                    range = Choices.PORTS,
                ) { v ->
                    update { it.copy(port = v) }
                }
                SwitchRow(stringResource(R.string.settings_open_loopback), stringResource(R.string.settings_open_loopback_note), current.openLoopback) { on ->
                    update { it.copy(openLoopback = on) }
                }
                // The keys belong with the connection they open, not a card of their own.
                Text(stringResource(R.string.settings_keys), Modifier.padding(top = Dimens.row), style = MaterialTheme.typography.titleSmall)
                // Warned while either the saved setting or the running server lets keyless apps in.
                val keyless = current.openLoopback || running?.settings?.openLoopback == true
                KeysPanel(keys, installed, keyless, model::addKey, model::revokeKey, model::setPermissions, model::timeLeftMs)
                Expandable(stringResource(R.string.settings_advanced), stringResource(R.string.settings_advanced_summary)) {
                    TextRow(
                        stringResource(R.string.settings_hosts),
                        stringResource(R.string.settings_hosts_note),
                        current.extraHosts,
                        "phone.tailnet.ts.net",
                    ) { v ->
                        update { it.copy(extraHosts = v) }
                    }
                    TextRow(
                        stringResource(R.string.settings_cors),
                        stringResource(R.string.settings_cors_note),
                        current.corsOrigins,
                        "http://localhost:3000",
                    ) { v ->
                        update { it.copy(corsOrigins = v) }
                    }
                    SwitchRow(stringResource(R.string.settings_external), stringResource(R.string.settings_external_note), current.allowExternalStart) { on ->
                        update { it.copy(allowExternalStart = on) }
                    }
                }
            }
        }

        item(key = "model") {
            Panel {
                Expandable(stringResource(R.string.settings_model)) {
                    ChoiceRow(
                        stringResource(R.string.settings_reasoning),
                        stringResource(R.string.settings_when_unset),
                        options = ThinkingDefault.entries.map { it to stringResource(it.words) },
                        selected = current.thinking,
                        onSelect = { v -> update { it.copy(thinking = v) } },
                    )
                    val greedy = stringResource(R.string.settings_temperature_greedy)
                    MenuRow(
                        stringResource(R.string.settings_temperature),
                        stringResource(R.string.settings_when_unset),
                        options = Choices.TEMPERATURES.map { it to (if (it == 0f) greedy else "%.1f".format(it)) },
                        selected = Choices.nearestTemperature(current.temperature),
                        onSelect = { v -> update { it.copy(temperature = v) } },
                    )
                    SwitchRow(
                        stringResource(R.string.settings_keep_reasoning),
                        stringResource(R.string.settings_keep_reasoning_note),
                        current.keepReasoningInHistory,
                    ) { on -> update { it.copy(keepReasoningInHistory = on) } }
                }
            }
        }
        item(key = "performance") {
            Panel {
                Expandable(stringResource(R.string.settings_performance)) {
                    val active by model.activeThreads.collectAsState()
                    val automatic = stringResource(R.string.threads_auto)
                    MenuRow(
                        stringResource(R.string.settings_threads),
                        active?.let { stringResource(R.string.settings_threads_now, it) } ?: stringResource(R.string.settings_threads_idle),
                        options = Choices.threads(model.cpuCores).map { n -> n to if (n == 0) automatic else n.toString() },
                        selected = current.threads,
                        onSelect = { v -> update { it.copy(threads = v, maxResidentModels = if (v > 0) 1 else it.maxResidentModels) } },
                    )
                    Text(
                        stringResource(R.string.settings_threads_note),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
    val side: LazyListScope.() -> Unit = {
        item(key = "background") {
            Panel {
                Expandable(stringResource(R.string.settings_background)) {
                    val context = LocalContext.current
                    SwitchRow(stringResource(R.string.settings_boot), null, current.startAtBoot) { on -> update { it.copy(startAtBoot = on) } }
                    // HyperOS decides, with a permission no app can read, whether Android may
                    // restart the server after its process dies, and whether it may start at boot.
                    // Measured on the POCO: without it a crash ended serving for good; with it the
                    // server was back in two seconds. So the row is always there on these phones.
                    if (isXiaomi()) {
                        Row(
                            Modifier.heightIn(min = Dimens.touch),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(stringResource(R.string.settings_autostart_title), style = MaterialTheme.typography.bodyLarge)
                                Text(
                                    stringResource(R.string.settings_autostart),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            Action(stringResource(R.string.action_open), onClick = { openAutostart(context) })
                        }
                    }
                    ChoiceRow(
                        stringResource(R.string.settings_wake),
                        options = WakePolicy.entries.map { it to stringResource(it.words) },
                        selected = current.wake,
                        onSelect = { v -> update { it.copy(wake = v) } },
                    )
                    MenuRow(
                        stringResource(R.string.settings_battery_floor),
                        stringResource(R.string.settings_battery_floor_note),
                        options = Choices.BATTERY_FLOORS.map { percent ->
                            percent to if (percent == 0) stringResource(R.string.never) else stringResource(R.string.battery_below, percent)
                        },
                        selected = current.minBatteryPercent,
                        onSelect = { v -> update { it.copy(minBatteryPercent = v) } },
                    )
                    BatteryOptimisation()
                }
            }
        }

        item(key = "limits") {
            Panel {
                Expandable(
                    stringResource(R.string.settings_limits),
                    stringResource(R.string.settings_limits_summary, current.maxQueued, current.maxPerClient),
                ) {
                    val seconds = stringResource(R.string.unit_seconds)
                    NumberRow(stringResource(R.string.settings_max_queued), value = current.maxQueued, range = Choices.QUEUE_SIZES) { v ->
                        update { it.copy(maxQueued = v) }
                    }
                    NumberRow(stringResource(R.string.settings_max_per_client), value = current.maxPerClient, range = Choices.PER_CLIENT) { v ->
                        update { it.copy(maxPerClient = v) }
                    }
                    NumberRow(
                        stringResource(R.string.settings_queue_timeout),
                        value = current.queueTimeoutSeconds,
                        range = Choices.QUEUE_TIMEOUT_SECONDS,
                        suffix = seconds,
                    ) { v ->
                        update { it.copy(queueTimeoutSeconds = v) }
                    }
                    NumberRow(
                        stringResource(R.string.settings_request_timeout),
                        value = current.requestTimeoutSeconds,
                        range = Choices.REQUEST_TIMEOUT_SECONDS,
                        suffix = seconds,
                    ) { v ->
                        update { it.copy(requestTimeoutSeconds = v) }
                    }
                }
            }
        }

        item(key = "appearance") {
            Panel(stringResource(R.string.settings_appearance)) {
                ChoiceRow(
                    stringResource(R.string.settings_theme),
                    options = ThemeMode.entries.map { it to stringResource(it.words) },
                    selected = current.theme,
                    onSelect = { v -> update { it.copy(theme = v) } },
                )
            }
        }

        item(key = "about") {
            Panel(stringResource(R.string.settings_about)) {
                Text(stringResource(R.string.about_version, BuildConfig.VERSION_NAME), style = MaterialTheme.typography.bodyMedium)
                val muted = MaterialTheme.colorScheme.onSurfaceVariant
                Text(stringResource(R.string.about_runtime, ExecuTorchRuntime.VERSION), style = MaterialTheme.typography.bodySmall, color = muted)
                Text(stringResource(R.string.about_api), style = MaterialTheme.typography.bodySmall, color = muted)
                Text(stringResource(R.string.about_license), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
    PanelColumns(wide, padding, Modifier.imePadding(), main = main, side = side)
}

@Composable
private fun KeysPanel(
    keys: List<ApiKey>,
    installed: List<ModelEntry>,
    openLoopback: Boolean,
    onAdd: (String) -> Unit,
    onRevoke: (String) -> Unit,
    onPermissions: (String, (KeyPermissions) -> KeyPermissions) -> Unit,
    timeLeftMs: suspend (ApiKey) -> Long?,
) {
    // Inside the "API keys" expander already: a second card with the same title said it twice.
    Column(verticalArrangement = Arrangement.spacedBy(Dimens.row)) {
        Text(stringResource(R.string.settings_keys_note), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        keys.forEach { key ->
            var editing by remember(key.id) { mutableStateOf(false) }
            CopyRow(
                value = key.secret,
                label = key.name,
                shown = key.secret.take(KEY_HEAD) + "…" + key.secret.takeLast(KEY_TAIL),
                qr = true,
                sensitive = true,
                note = { KeySummary(key.permissions, builtIn = key.name == CONSOLE_KEY) },
                extra = {
                    Action(
                        stringResource(if (editing) R.string.key_permissions_done else R.string.key_permissions),
                        onClick = { editing = !editing },
                        modifier = Modifier.testTag("key_permissions:${key.name}"),
                    )
                    if (keys.size > 1) Action(stringResource(R.string.action_revoke), onClick = { onRevoke(key.id) }, destructive = true)
                },
            )
            if (editing) PermissionsEditor(key, installed, openLoopback, timeLeftMs) { change -> onPermissions(key.id, change) }
        }
        var name by remember { mutableStateOf("") }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Dimens.row)) {
            OutlinedTextField(name, { name = it }, Modifier.weight(1f), placeholder = { Text(stringResource(R.string.settings_key_new)) }, singleLine = true)
            OutlineButton(stringResource(R.string.action_add), onClick = {
                if (name.isNotBlank()) {
                    onAdd(name)
                    name = ""
                }
            })
        }
    }
}

/** What a key may do, in a line: its chat, and a pill when it may move what is in memory. */
@Composable
private fun KeySummary(permissions: KeyPermissions, builtIn: Boolean) {
    val models = permissions.models
    val chat = when {
        !permissions.chat -> stringResource(R.string.key_can_watch)
        models == null -> stringResource(R.string.key_can_chat_all)
        models.isEmpty() -> stringResource(R.string.key_can_chat_none)
        models.size == 1 -> stringResource(R.string.key_can_chat_one, models.first())
        else -> pluralStringResource(R.plurals.key_can_chat_some, models.size, models.size)
    }
    // Wraps: beside a key's two buttons there is not always room for both on one line.
    FlowRow(
        Modifier.padding(top = 2.dp),
        horizontalArrangement = Arrangement.spacedBy(Dimens.row),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(chat, style = MaterialTheme.typography.bodySmall)
        if (permissions.mayLoadUnload) Pill(stringResource(R.string.key_can_load), LocalTones.current.attention)
    }
    permissions.phoneMinutes?.let {
        Text(pluralStringResource(R.plurals.key_time_summary, it, it), style = MaterialTheme.typography.bodySmall)
    }
    // Chat in this app asks with this key: limiting it limits that screen too.
    if (builtIn) Text(stringResource(R.string.key_built_in), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/**
 * One key's permissions, saved as each is changed. Each control sends a change, applied to the
 * permissions as stored, so a second tap before the first is saved cannot undo it. Turning
 * "Every model" off starts from the models installed now, so the key loses nothing until a
 * model is unticked.
 */
@Composable
private fun PermissionsEditor(
    key: ApiKey,
    installed: List<ModelEntry>,
    openLoopback: Boolean,
    timeLeftMs: suspend (ApiKey) -> Long?,
    onChange: ((KeyPermissions) -> KeyPermissions) -> Unit,
) {
    val permissions = key.permissions
    Column(Modifier.padding(start = Dimens.row), verticalArrangement = Arrangement.spacedBy(Dimens.row)) {
        if (openLoopback) {
            // A caller with no key at all may chat with every model, which undoes any limit here.
            Text(stringResource(R.string.key_perm_open_loopback), style = MaterialTheme.typography.bodySmall, color = LocalTones.current.attention.color)
        }
        SwitchRow(stringResource(R.string.key_perm_chat), stringResource(R.string.key_perm_chat_note), permissions.chat) { on ->
            onChange { it.copy(chat = on) }
        }
        MenuRow(
            stringResource(R.string.key_time),
            stringResource(R.string.key_time_note),
            options = listOf<Pair<Int?, String>>(null to stringResource(R.string.key_time_none)) +
                PHONE_MINUTES.map { it to pluralStringResource(R.plurals.key_time_minutes, it, it) },
            selected = permissions.phoneMinutes,
            onSelect = { minutes -> onChange { it.copy(phoneMinutes = minutes) } },
        )
        TimeLeft(key, timeLeftMs)
        if (permissions.phoneMinutes == null) {
            SwitchRow(stringResource(R.string.key_perm_load), stringResource(R.string.key_perm_load_note), permissions.loadUnload) { on ->
                onChange { it.copy(loadUnload = on) }
            }
        } else {
            // A switch that does nothing would be a lie: a limited key may not, whatever is stored.
            Text(
                stringResource(R.string.key_perm_load_limited),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        val chosen = permissions.models
        SwitchRow(stringResource(R.string.key_perm_all_models), stringResource(R.string.key_perm_all_models_note), chosen == null) { every ->
            val now = installed.map { it.id }.toSet()
            onChange { it.copy(models = if (every) null else it.models ?: now) }
        }
        if (chosen != null) {
            // Installed models, then any still allowed that are not installed, so one can be removed.
            val ids = installed.map { it.id } + chosen.filter { id -> installed.none { it.id == id } }.sorted()
            ids.forEach { id ->
                val ticked = id in chosen
                Row(
                    Modifier.fillMaxWidth().heightIn(min = Dimens.touch)
                        .toggleable(ticked, role = Role.Checkbox) { on ->
                            // From the stored list; from every installed model if "Every model" was
                            // turned on meanwhile, so an untick still takes that one model away.
                            onChange { p -> p.copy(models = (p.models ?: installed.map { it.id }.toSet()).let { if (on) it + id else it - id }) }
                        },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Checkbox(ticked, onCheckedChange = null)
                    Text(
                        if (installed.any { it.id == id }) breakable(id) else stringResource(R.string.key_perm_not_installed, breakable(id)),
                        Modifier.padding(start = Dimens.row),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
            }
        }
    }
}

/** What the key has left this hour, kept current while it is on screen; nothing without a limit or while stopped. */
@Composable
private fun TimeLeft(key: ApiKey, timeLeftMs: suspend (ApiKey) -> Long?) {
    val left by produceState<Long?>(null, key) {
        while (true) {
            value = timeLeftMs(key)
            delay(TIME_LEFT_EVERY_MS)
        }
    }
    left?.let { Text(stringResource(R.string.key_time_left, Format.span(it.coerceAtLeast(0))), style = MaterialTheme.typography.bodySmall) }
}

/**
 * Whether Android may defer the app. Not needed on the phones measured (the foreground
 * service alone kept the server reachable in Doze), so it is a setting here rather than a
 * warning on the console. It opens the system's list rather than asking directly: the direct
 * request needs a permission Play reserves for apps that cannot work without it.
 */
@Composable
private fun BatteryOptimisation() {
    val context = LocalContext.current
    val resumes = resumeCount()
    val exempt = remember(resumes) { context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName) }
    Row(Modifier.heightIn(min = Dimens.touch), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        Column(Modifier.weight(1f)) {
            Text(stringResource(R.string.settings_optimisation), style = MaterialTheme.typography.bodyLarge)
            Text(
                stringResource(if (exempt) R.string.settings_optimisation_off else R.string.settings_optimisation_on),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (!exempt) {
            Action(stringResource(R.string.action_exempt), onClick = {
                context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            })
        }
    }
}

private fun isXiaomi() = Build.MANUFACTURER.lowercase() in setOf("xiaomi", "poco", "redmi")

private fun openAutostart(context: Context) {
    val autostart = Intent().setClassName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity")
    val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, "package:${context.packageName}".toUri())
    runCatching { context.startActivity(autostart) }.onFailure { context.startActivity(details) }
}

/** What a key's phone time can be set to, in minutes an hour. */
private val PHONE_MINUTES = listOf(5, 10, 15, 30)
private const val TIME_LEFT_EVERY_MS = 2_000L

private const val KEY_HEAD = 6
private const val KEY_TAIL = 4
