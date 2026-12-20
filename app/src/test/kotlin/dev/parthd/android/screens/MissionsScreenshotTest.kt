package dev.parthd.android.screens

import dev.parthd.android.MachineId
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.missions.MissionContent
import dev.parthd.android.missions.MissionRow
import dev.parthd.android.missions.MissionTab
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.android.missions.WorkerWait
import dev.parthd.protocol.MissionFeature
import dev.parthd.protocol.MissionSnapshot
import dev.parthd.protocol.MissionState
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkerState
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w400dp-h900dp-xxhdpi")
class MissionsScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private fun list(dark: Boolean) = compose.screenshot(if (dark) "missions-list-dark" else "missions-list-light", dark) {
        val now = System.currentTimeMillis() / 1000
        val rows = listOf(
            MissionRow("o1", MachineId("box"), "Workstation", "Checkout redesign", MissionState.Running, "shop", 3, 7, now - 5_400, now - 60, null),
            MissionRow("o2", MachineId("box"), "Workstation", "Search relevance", MissionState.Paused, "search", 2, 5, now - 86_400, now - 7_200, null),
            MissionRow("o3", MachineId("lap"), "Laptop", "Billing exports", MissionState.Completed, "billing", 6, 6, now - 259_200, now - 172_800, null),
            MissionRow("o4", MachineId("box"), "Workstation", "Onboarding emails", MissionState.OrchestratorTurn, "growth", 0, 0, now - 600, now - 30, null),
        )
        Box(Modifier.height(700.dp)) {
            MissionsScreen(MissionsState.Loaded(rows), onBack = {}, onMission = {}, onNewMission = {}, canStart = true)
        }
    }

    private fun detail(dark: Boolean) = compose.screenshot(if (dark) "mission-detail-dark" else "mission-detail-light", dark) {
        val mission = MissionSnapshot(
            state = MissionState.Running,
            title = NonBlankString("Checkout redesign"),
            workingDirectory = NonBlankString("/work/shop"),
            features = listOf(
                MissionFeature("cart-api", status = "completed", milestone = NonBlankString("core-api"), workerSessionIds = listOf("w1")),
                MissionFeature("price-rules", status = "completed", milestone = NonBlankString("core-api"), workerSessionIds = listOf("w2")),
                MissionFeature("core-api-validation", status = "completed", milestone = NonBlankString("core-api"), skillName = NonBlankString("scrutiny-validator"), workerSessionIds = listOf("v1")),
                MissionFeature("checkout-form", status = "in_progress", milestone = NonBlankString("checkout-ui"), currentWorkerSessionId = "w3", workerSessionIds = listOf("w3")),
                MissionFeature("address-autofill", status = "pending", milestone = NonBlankString("checkout-ui")),
                MissionFeature("payment-retry", status = "pending", milestone = NonBlankString("payments")),
                MissionFeature("receipt-email", status = "pending", milestone = NonBlankString("payments")),
            ),
            workerSessionIds = listOf("w1", "w2", "v1", "w3"),
            workerStates = mapOf(
                "w1" to WorkerState("2025-01-01T10:00:00Z", "2025-01-01T10:20:00Z", 0),
                "w2" to WorkerState("2025-01-01T10:21:00Z", "2025-01-01T10:40:00Z", 0),
                "v1" to WorkerState("2025-01-01T10:41:00Z", "2025-01-01T10:50:00Z", 0),
                "w3" to WorkerState("2025-01-01T10:51:00Z"),
            ),
        )
        Box(Modifier.height(700.dp)) {
            MissionContent(
                orchestratorId = "o1",
                title = "Checkout redesign",
                mission = mission,
                listed = MissionRow("o1", MachineId("box"), "Workstation", "Checkout redesign", MissionState.Running, "shop", 3, 7, 0, 0, 4_980_000),
                status = ChatStatus.Ready,
                nowMs = System.currentTimeMillis(),
                tab = MissionTab.Mission,
                onTab = {},
                waitOf = { if (it == "w3") WorkerWait.Approval else null },
                onBack = {},
                onRetry = {},
                onPause = {},
                onResume = { true },
                onOpenWorker = {},
                chat = {},
            )
        }
    }

    @Test fun missionsListDark() = list(dark = true)

    @Test fun missionsListLight() = list(dark = false)

    @Test fun missionDetailDark() = detail(dark = true)

    @Test fun missionDetailLight() = detail(dark = false)
}
