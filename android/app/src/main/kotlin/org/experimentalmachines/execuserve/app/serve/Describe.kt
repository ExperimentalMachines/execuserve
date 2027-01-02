package org.experimentalmachines.execuserve.app.serve

import android.content.Context
import org.experimentalmachines.execuserve.app.R
import org.experimentalmachines.execuserve.app.models.DownloadState
import org.experimentalmachines.execuserve.app.text.Format
import org.experimentalmachines.execuserve.engine.Admission
import org.experimentalmachines.execuserve.engine.EngineStatus
import org.experimentalmachines.execuserve.engine.LaneState
import org.experimentalmachines.execuserve.host.CONSOLE_KEY
import org.experimentalmachines.execuserve.host.ServeHost

/** The notification's words for what the server is doing. */
object Describe {

    fun notification(context: Context, state: ServeHost.State?, status: EngineStatus?, download: DownloadState?): Pair<String, String> {
        val downloading = download?.let { context.getString(R.string.notif_downloading, it.id, Format.percent(it.bytes, it.total)) }
        return when (state) {
            is ServeHost.State.Running -> {
                val where = state.endpoints.firstOrNull()?.url?.removePrefix("http://")?.removeSuffix("/v1") ?: state.settings.port.toString()
                // Hosting's own state first (paused matters most); a download rides along.
                context.getString(R.string.notif_serving, where) to listOfNotNull(activity(context, status), downloading).joinToString(" · ")
            }
            ServeHost.State.Starting -> context.getString(R.string.notif_starting) to (downloading ?: context.getString(R.string.status_starting_hint))
            ServeHost.State.Stopping -> context.getString(R.string.notif_stopping) to context.getString(R.string.status_stopping_hint)
            else -> context.getString(R.string.app_name) to (downloading ?: context.getString(R.string.notif_idle))
        }
    }

    /** One line: whether requests are refused, else what the lane is doing and how many wait. */
    private fun activity(context: Context, status: EngineStatus?): String = when {
        status == null -> context.getString(R.string.status_engine_starting)
        // Refusing new requests matters more than being idle: said first.
        status.admission == Admission.PAUSED_THERMAL -> context.getString(R.string.status_paused_hot)
        status.admission == Admission.PAUSED_BATTERY -> context.getString(R.string.status_paused_battery)
        // Between requests the lane is idle for a moment with one already queued: that is
        // not "ready", it is a request about to start.
        status.lane == LaneState.IDLE && status.queued > 0 ->
            context.resources.getQuantityString(R.plurals.notif_queued, status.queued, status.queued)
        status.queued > 0 -> context.resources.getQuantityString(R.plurals.notif_waiting, status.queued, laneLine(context, status), status.queued)
        else -> laneLine(context, status)
    }

    private fun laneLine(context: Context, status: EngineStatus): String {
        val running = status.running
        val client = if (running?.client == CONSOLE_KEY) context.getString(R.string.client_chat) else running?.client.orEmpty()
        val several = status.jobs.size
        if (several > 1) return context.resources.getQuantityString(R.plurals.host_activity_serving, several, several)
        return when (status.lane) {
            LaneState.IDLE -> ready(context, status)
            LaneState.LOADING -> context.getString(
                R.string.host_activity_loading,
                status.loading ?: running?.model ?: context.getString(R.string.status_a_model),
            )
            LaneState.PREFILLING -> context.getString(R.string.host_activity_reading, client)
            LaneState.GENERATING -> context.resources.getQuantityString(
                R.plurals.notif_answering,
                running?.generatedTokens ?: 0,
                running?.generatedTokens ?: 0,
                client,
            )
            LaneState.WEDGED -> context.getString(R.string.notif_wedged)
            LaneState.STOPPED -> context.getString(R.string.look_stopped)
        }
    }

    /** Ready, and what is in memory: one model by name, several by count, so it fits one line. */
    private fun ready(context: Context, status: EngineStatus): String = when (status.resident.size) {
        0 -> context.getString(R.string.notif_ready_no_model)
        1 -> context.getString(R.string.notif_ready_model, status.resident.single().id)
        else -> context.resources.getQuantityString(R.plurals.notif_ready_models, status.resident.size, status.resident.size)
    }
}
