package dev.parthd.android.screens

import dev.parthd.android.MachineId

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.AskUserPrompt
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.ComposerMenuSheet
import dev.parthd.android.chat.ComposerPicker
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.PermissionPrompt
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import dev.parthd.android.chat.PickerContent
import dev.parthd.android.chat.SessionDetails
import dev.parthd.android.chat.SessionFacts
import dev.parthd.android.chat.SessionMenu
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineProjectPicker
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.Endpoint
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionEvent
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.SkillInfo
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * S12 LayoutGauntlet coverage for R4 screens and sheets (D, E, F, G, H, I, P, Q) across every
 * [LayoutProfile.Standard] window profile (narrow, 2x large font, short landscape, RTL).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class R4LayoutGauntletTest {
    @get:Rule val compose = createComposeRule()

    private val models = listOf(
        ModelInfo("glm-5-3-flash", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high", tokenMultiplier = 0.06),
        ModelInfo("sonnet-5-5", NonBlankString("Sonnet 5.5"), NonBlankString("Sonnet 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high", tokenMultiplier = 0.8),
        ModelInfo("opus-5-5", NonBlankString("Opus 5.5"), NonBlankString("Opus 5.5"), "anthropic", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high", tokenMultiplier = 1.6),
    )

    private val settings = SessionSettings(
        modelId = models.first().id,
        reasoningEffort = "high",
        autonomyLevel = "high",
        availableAutonomyLevels = listOf("off", "low", "medium", "high"),
    )

    @Test
    fun approvalPromptPassesGauntlet() {
        val request = PermissionRequest(
            "s1",
            "r1",
            listOf(
                ToolConfirmation(
                    ToolUse("t1", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run unit tests"), "command" to JsonPrimitive("./gradlew :app:testDebugUnitTest")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("Yes, and always allow low impact commands"), NonBlankString("proceed_auto_run_low")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        compose.runLayoutGauntlet(content = { PermissionPrompt(request, 1, 2, online = true) {} }) {
            control("Approval header", compose.onNodeWithText("Waiting for your approval"), minWidth = 40.dp, minHeight = 16.dp)
            control("Approval counter", compose.onNodeWithText("Approval 1 of 2"), minWidth = 30.dp, minHeight = 14.dp)
            control("Allow option", compose.onNodeWithText("Yes, allow"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
            control("Cancel option", compose.onNodeWithText("No, cancel"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
        }
    }

    @Test
    fun askUserPromptPassesGauntlet() {
        val request = AskUserRequest(
            "s1",
            "q1",
            "tool-1",
            listOf(
                AskUserQuestion(1, "Feedback", "When a Stop fails, what should the composer show?", listOf("Put text back", "Keep queued", "Show notice")),
                AskUserQuestion(2, "Tests", "Should regression tests run too?", listOf("Yes", "No")),
            ),
        )
        compose.runLayoutGauntlet(content = { AskUserPrompt(request, online = true, onCancel = {}) {} }) {
            val actions = listOf(
                control("Ask Cancel", compose.onNodeWithText("Cancel"), minWidth = 36.dp, minHeight = 36.dp),
                control("Ask Next", compose.onNodeWithText("Next question"), minWidth = 44.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(actions)
            control("Topic tab", compose.onNodeWithText("Feedback"), minWidth = 24.dp, minHeight = 20.dp)
        }
    }

    @Test
    fun modelPickerSheetPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}, scrollable = false) {
                    PickerContent(ComposerPicker.Model, settings, models, emptyList(), emptyList(), {}, {}, {}, onEffort = {})
                }
            }
        }) {
            control("Model search", compose.onNodeWithText("Search Models"), minWidth = 80.dp, minHeight = 16.dp)
            control("Effort control", compose.onNode(hasContentDescription("Effort: High")), minWidth = 80.dp, minHeight = 16.dp)
        }
    }

    @Test
    fun autonomySheetPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}) {
                    PickerContent(ComposerPicker.Autonomy, settings, models, emptyList(), emptyList(), {}, {}, {})
                }
            }
        }) {
            control("Autonomy heading", compose.onNodeWithText("AUTONOMY"), minWidth = 32.dp, minHeight = 12.dp)
            control("High autonomy row", compose.onNodeWithText("High"), minWidth = 32.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun composerMenuSheetPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}) {
                    ComposerMenuSheet(
                        settings = settings,
                        mcpServers = listOf(SessionEvent.McpServer("linear", "connected"), SessionEvent.McpServer("github", "connected")),
                        skills = listOf(SkillInfo("review"), SkillInfo("commit")),
                        ready = true,
                        onOpenPicker = {},
                        onToggleSpec = {},
                        onAddPhotos = {},
                        onAddFiles = {},
                        onTakePhoto = {},
                    )
                }
            }
        }) {
            control("Connectors row", compose.onNodeWithText("Connectors"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Spec Mode row", compose.onNodeWithText("Spec Mode"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Add photos row", compose.onNodeWithText("Add photos"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Add files row", compose.onNodeWithText("Add files"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Take photo row", compose.onNodeWithText("Take a photo"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun chatScreenWithApprovalAndQueuedMessagesPassesGauntlet() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val broker = ApprovalsBroker()
        val daemons = DaemonHarness(broker)
        var chat: ChatController? = null
        try {
            val daemon = ScriptedDaemon(
                "[]",
                loadExtra = ""","cwd":"/workspace/anDroid","queuedMessages":[{"id":"q-1","text":"Follow up once tests pass"}]""",
            )
            val connection = runBlocking { daemons.connect(daemon) }
            val controller = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { chat = it }
            runBlocking {
                controller.status.await { it == ChatStatus.Ready }
                controller.state.await { it.settings != null && it.queued.isNotEmpty() }
                controller.models.await { it.isNotEmpty() }
            }
            daemon.request(
                "perm-gauntlet-1",
                "daemon.request_permission",
                """{"sessionId":"$SESSION","toolUses":[
                    {"toolUse":{"id":"t1","name":"Execute","input":{"summary":"Run unit tests","command":"./gradlew :app:testDebugUnitTest"}},"confirmationType":"exec","details":{"impactLevel":"medium"}}
                ],"options":[
                    {"label":"Yes, allow","value":"proceed_once"},
                    {"label":"Yes, and always allow low impact commands","value":"proceed_auto_run_low"},
                    {"label":"No, cancel","value":"cancel"}
                ]}""",
            )
            runBlocking { controller.state.await { it.pendingPermissions.isNotEmpty() } }
            compose.runLayoutGauntlet(content = {
                ChatScreen(controller, "Fix queued discard", onBack = {}, machineName = "dev-workstation")
            }) {
                control("Approval header", compose.onNodeWithText("Waiting for your approval"), minWidth = 40.dp, minHeight = 16.dp)
                control("Tool preview", compose.onNodeWithText("Run unit tests"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
                control("Allow option", compose.onNodeWithText("Yes, allow"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
                control("Cancel option", compose.onNodeWithText("No, cancel"), minWidth = 40.dp, minHeight = 20.dp, scrollTo = true)
            }
        } finally {
            chat?.close()
            daemons.close()
            scope.cancel()
        }
    }

    @Test
    fun machineProjectSheetPassesGauntlet() {
        val local = MachineUi(Machine(MachineId("m1"), "Local", Kind.BYOM, "", "", listOf("/workspace/anDroid", "/workspace/forge"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val cloud = MachineUi(Machine(MachineId("m2"), "Cloud", Kind.MANAGED, "", "", listOf("/workspace/nebula"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}) {
                    MachineProjectPicker(
                        machines = listOf(local, cloud),
                        selectedMachineId = local.machine.id,
                        projects = local.machine.repoDirs,
                        selectedProject = "/workspace/anDroid",
                        onSelectMachine = {},
                        onSelectProject = {},
                    )
                }
            }
        }) {
            control("Local card", compose.onNodeWithText("Local"), minWidth = 32.dp, minHeight = 16.dp, scrollTo = true)
            control("Add project", compose.onNodeWithText("Add new project"), minWidth = 48.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun machineConnectionSheetPassesGauntlet() {
        val local = MachineUi(Machine(MachineId("m1"), "Local", Kind.BYOM, "", "", listOf("/workspace/anDroid"), null, ConnectionMode.RELAY), MachineStatus.Online)
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                MachineSheet(
                    machine = local,
                    prefs = MachinePrefs(ConnectionMode.AUTO, "ws://192.168.1.20:47125"),
                    endpoint = Endpoint.Direct("ws://192.168.1.20:47125"),
                    onSave = {},
                    onDismiss = {},
                )
            }
        }) {
            val buttons = listOf(
                control("Machine cancel", compose.onNodeWithText("Cancel"), minWidth = 36.dp, minHeight = 36.dp, scrollTo = true),
                control("Machine save", compose.onNodeWithText("Save"), minWidth = 36.dp, minHeight = 36.dp, scrollTo = true),
            )
            assertNoRowOverlap(buttons)
        }
    }

    @Test
    fun sessionPanelSheetPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}) {
                    SessionDetails(
                        facts = SessionFacts("session-01", "dev-workstation", "/workspace/anDroid", "0.245.0", "GLM-5.3-Flash"),
                        onContextUsage = {},
                        title = "Fix queued discard on Stop",
                        branch = "fix-queued-discard",
                        additions = 41,
                        deletions = 9,
                        canRename = true,
                        onRename = {},
                        onOpenChanges = {},
                    )
                }
            }
        }) {
            control("Panel title", compose.onNodeWithText("Fix queued discard on Stop"), minWidth = 60.dp, minHeight = 16.dp, scrollTo = true)
            control("Changes row", compose.onNodeWithText("Changes"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Context row", compose.onNodeWithText("View context usage"), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
        }
    }

    @Test
    fun sessionMenuSheetPassesGauntlet() {
        compose.runLayoutGauntlet(content = {
            Box(Modifier.fillMaxSize()) {
                BottomSheet(visible = true, onDismiss = {}) {
                    SessionMenu(ready = true, cwd = "/workspace/anDroid", onAction = {})
                }
            }
        }) {
            control("Rename item", compose.onNode(hasText("Rename")), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Copy markdown", compose.onNode(hasText("Copy as Markdown")), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
            control("Details item", compose.onNode(hasText("Session details")), minWidth = 40.dp, minHeight = 16.dp, scrollTo = true)
        }
    }
}
