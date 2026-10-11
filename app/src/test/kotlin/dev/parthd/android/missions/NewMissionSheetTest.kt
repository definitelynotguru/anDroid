package dev.parthd.android.missions

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performScrollTo
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(qualifiers = "w411dp-h891dp")
class NewMissionSheetTest {
    @get:Rule val compose = createComposeRule()

    private val machines = listOf(machine("a", "Alpha", "/alpha"), machine("b", "Beta", "/beta"))
    private var visible by mutableStateOf(true)
    private val started = mutableListOf<MissionDraft>()

    private fun show() = compose.setContent {
        FactoryTheme {
            NewMissionSheet(
                visible = visible,
                machines = machines,
                folders = { it.machine.repoDirs },
                state = NewMissionState.Idle,
                onStart = { started += it },
                onProceed = {},
                onBackToForm = {},
                onDismiss = { visible = false },
            )
        }
    }

    @Test
    fun theFormOpens() {
        show()
        compose.onNodeWithText("New Mission").assertIsDisplayed()
        compose.onNodeWithText("Start mission").performScrollTo().assertIsDisplayed()
    }

    private fun machine(id: String, name: String, dir: String) =
        MachineUi(Machine(id, name, Kind.BYOM, "", "", listOf(dir), null, ConnectionMode.RELAY), MachineStatus.Online)
}
