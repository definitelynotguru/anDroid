package dev.parthd.android.screens

import androidx.compose.runtime.Composable
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.home.Account
import dev.parthd.android.home.Connection
import dev.parthd.android.home.Sidebar
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.sessions.SessionsState
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.Workstream

/** The sidebar as the app fills it, for the shell's screenshots. */
@Composable
internal fun ShotSidebar(
    sessions: SessionsState,
    toggle: () -> Unit,
    selected: String? = null,
    workstreams: CloudState<List<Workstream>>? = null,
    selectedWorkstream: String? = null,
) = Sidebar(
    sessions = sessions,
    account = Account("parth@factory.ai"),
    connection = Connection.One("Workstation"),
    inboxCount = 1,
    onToggle = toggle,
    onNewSession = {},
    onSearch = {},
    onMissions = {},
    onInbox = {},
    onSession = {},
    onAccount = {},
    onSettings = {},
    selected = { it.id == selected },
    workstreams = workstreams,
    selectedWorkstream = selectedWorkstream,
)

/** The New session screen on [machine], with its settings loaded. */
@Composable
internal fun ShotNewSession(machine: MachineUi) {
    val defaults = SessionDefaults(SessionSettings("m1", "high", interactionMode = MODE_NORMAL, autonomyLevel = "low"), listOf(ModelInfo("m1", NonBlankString("Model One"))))
    NewSessionScreen(listOf(machine), { it.machine.repoDirs }, { defaults }, {}, null, { _, _, _, _, _ -> true })
}
