package dev.parthd.android.workstreams

import androidx.compose.runtime.Composable
import dev.parthd.android.auth.AuthState
import dev.parthd.android.cloud.CloudFeed
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.machines.MachineUi
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream
import kotlinx.coroutines.flow.StateFlow

internal const val WORKSTREAMS_SECTION_TAG = "workstreams section"

sealed interface Reach {
    data class Ready(val machineId: String, val machine: String) : Reach
    data class Connecting(val machine: String) : Reach
    data class Down(val machine: String) : Reach
    data object NotListed : Reach
}

internal fun machineOf(session: SessionRef, machines: List<MachineUi>): MachineUi? = null

internal fun reachOf(session: SessionRef, machines: List<MachineUi>): Reach = Reach.NotListed

@Composable
internal fun <T> CloudFeed<T>.collectShown(): CloudState<T> = value

@Composable
internal fun sidebarWorkstreams(auth: StateFlow<AuthState>, feed: CloudFeed<List<Workstream>>): CloudState<List<Workstream>>? = null
