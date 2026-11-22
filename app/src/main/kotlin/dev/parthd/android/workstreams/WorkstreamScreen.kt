package dev.parthd.android.workstreams

import androidx.compose.runtime.Composable
import dev.parthd.android.OpenSession
import dev.parthd.android.cloud.CloudState
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.Workstream

internal fun workstreamTabTag(id: String) = "workstream tab $id"

internal fun agentCardTag(id: String) = "agent card $id"

@Composable
internal fun WorkstreamScreen(
    state: CloudState<List<Workstream>>,
    id: String,
    fallbackTitle: String,
    reachOf: (SessionRef) -> Reach,
    onBack: () -> Unit,
    onOpen: (OpenSession) -> Unit,
    orchestratorChat: @Composable (machineId: String) -> Unit,
    clock: () -> Long = System::currentTimeMillis,
) {
}
