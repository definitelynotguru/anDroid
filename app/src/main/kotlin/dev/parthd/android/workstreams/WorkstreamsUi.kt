package dev.parthd.android.workstreams

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.R
import dev.parthd.android.auth.AuthState
import dev.parthd.android.cloud.CloudFeed
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import kotlinx.coroutines.flow.StateFlow

internal const val WORKSTREAMS_SECTION_TAG = "workstreams section"

/** Whether the app can open a workstream's session live now. */
sealed interface Reach {
    data class Ready(val machineId: String, val machine: String) : Reach

    data class Connecting(val machine: String) : Reach

    /** Listed, but asleep, offline, or failing. */
    data class Down(val machine: String) : Reach

    /** On none of the account's listed machines, such as a mission computer. */
    data object NotListed : Reach
}

internal val Reach.machineName: String?
    get() = when (this) {
        is Reach.Ready -> machine
        is Reach.Connecting -> machine
        is Reach.Down -> machine
        Reach.NotListed -> null
    }

/** The REST list's `droidStatus` while a turn runs. */
internal val SessionRef.working: Boolean get() = droidStatus == "running"

/** [SessionRef.droidStatus] in the app's words, or as the list spells it when the app has none. */
@Composable
internal fun statusText(session: SessionRef): String? = when (val status = session.droidStatus) {
    null -> null
    "running" -> stringResource(R.string.session_status_working)
    "idle" -> stringResource(R.string.session_status_idle)
    else -> status.replace('_', ' ').replaceFirstChar { it.uppercase() }
}

/** The drawable for a workstream's Lucide symbol. Only `terminal` has its own; the rest share the bot. */
internal fun symbolIcon(symbol: String?): Int = if (symbol == "terminal") R.drawable.ic_terminal else R.drawable.ic_bot

@Composable
internal fun reachNote(reach: Reach): String? = when (reach) {
    is Reach.Ready -> null
    is Reach.Connecting -> stringResource(R.string.workstream_connecting, reach.machine)
    is Reach.Down -> stringResource(R.string.workstream_cant_reach, reach.machine)
    Reach.NotListed -> stringResource(R.string.workstream_not_listed)
}

/** The listed machine [session] runs on: its computer, or, for a session with none, the machine on its host. */
internal fun machineOf(session: SessionRef, machines: List<MachineUi>): MachineUi? {
    val computerId = session.computerId
    if (computerId != null) return machines.firstOrNull { it.machine.id == computerId }
    val hostId = session.hostId ?: return null
    return machines.firstOrNull { it.machine.hostId == hostId }
}

internal fun reachOf(session: SessionRef, machines: List<MachineUi>): Reach {
    val ui = machineOf(session, machines) ?: return Reach.NotListed
    return when {
        ui.status == MachineStatus.Online -> Reach.Ready(ui.machine.id, ui.machine.name)
        ui.status == MachineStatus.Connecting || ui.waking -> Reach.Connecting(ui.machine.name)
        else -> Reach.Down(ui.machine.name)
    }
}

/** This feed's state, asked for while the caller is composed and started. The first frame reads [CloudFeed.value]. */
@Composable
internal fun <T> CloudFeed<T>.collectShown(): CloudState<T> {
    LifecycleStartEffect(this) {
        val hide = show()
        onStopOrDispose { hide() }
    }
    val current by this.state.collectAsStateWithLifecycle(value)
    return current
}

/** The sidebar's workstreams, or null while no one is signed in, which hides the section and asks for nothing. */
@Composable
internal fun sidebarWorkstreams(auth: StateFlow<AuthState>, feed: CloudFeed<List<Workstream>>): CloudState<List<Workstream>>? {
    val signedIn by auth.collectAsStateWithLifecycle()
    if (signedIn !is AuthState.SignedIn) return null
    return feed.collectShown()
}
