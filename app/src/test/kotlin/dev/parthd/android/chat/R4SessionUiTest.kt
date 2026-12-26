package dev.parthd.android.chat

import dev.parthd.android.MachineId

import android.content.ClipboardManager
import android.content.Context
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.getUnclippedBoundsInRoot
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocusable
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.click
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineProjectPicker
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.components.BottomSheet
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.components.SurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class R4SessionUiTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    @Before
    @After
    fun clearFileProviderCache() {
        // FileProvider caches PathStrategy statically per authority, which goes stale across Robolectric temp dirs.
        val cache = androidx.core.content.FileProvider::class.java.getDeclaredField("sCache")
        cache.isAccessible = true
        (cache.get(null) as? MutableMap<*, *>)?.clear()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        daemons.close()
        scope.cancel()
    }

    private fun readyChat(
        transcript: String = "[]",
        gitDiff: String = """{"success":true,"data":{"diff":"","unstagedDiff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/Chat.kt","additions":18,"deletions":6,"status":"modified"}],"unstagedTotalAdditions":18,"unstagedTotalDeletions":6,"stagedFiles":[],"untrackedFiles":[]}}""",
        loadExtra: String = ""","cwd":"/workspace/anDroid"""",
    ): Pair<ScriptedDaemon, ChatController> {
        val daemon = ScriptedDaemon(transcript, loadExtra = loadExtra, gitDiff = gitDiff)
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.state.await { it.settings != null }
            chat.models.await { it.isNotEmpty() }
        }
        return daemon to chat
    }

    /** S10 review-2 warning 1: ChatScreen propagates SurfaceFocus.covered to AskUserPrompt. */
    @Test
    fun coveredChatScreenPropagatesSurfaceFocusToAskUserPrompt() {
        val (_, chat) = readyChat()
        var outerCovered by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = outerCovered, autoFocusApprovals = false)) {
                    ChatScreen(chat, "Fix queued discard", onBack = {}, machineName = "dev-workstation")
                }
            }
        }
        val question = AskUserRequest(
            SESSION,
            "q-cov",
            "tool-1",
            listOf(AskUserQuestion(1, "Feedback", "Pick composer behavior", listOf("Keep queued", "Restore text"))),
        )
        val answers = mutableListOf<AskUserAnswer>()
        val waiter = Thread {
            runBlocking {
                answers += broker.handlersFor(MachineId("box")).onAskUser(question)
            }
        }.apply { start() }
        runBlocking { chat.state.await { it.pendingQuestions.isNotEmpty() } }
        compose.waitForIdle()

        compose.onNodeWithText("Keep queued").performClick()
        compose.onNodeWithText("Cancel").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<AskUserAnswer>(), answers)
        compose.onNodeWithText("Exit AskUser?").assertDoesNotExist()

        outerCovered = false
        compose.waitForIdle()
        compose.onNodeWithText("Keep queued").performClick()
        waiter.join(5_000)
        assertEquals(1, answers.size)
        assertEquals("Keep queued", answers.single().answers.single().answer)
    }

    /** S10 review-2 warning 2: PermissionOptions parent Column refuses focus when covered. */
    @Test
    fun coveredPermissionOptionsParentColumnCannotHoldFocusOrAcceptKeys() {
        val request = PermissionRequest(
            SESSION,
            "p-cov",
            listOf(ToolConfirmation(ToolUse("t1", "Execute", JsonObject(mapOf("command" to JsonPrimitive("./gradlew test")))), "execute", ConfirmationDetails("execute", impactLevel = "medium"))),
            listOf(PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel"))),
        )
        val answers = mutableListOf<PermissionAnswer>()
        var covered by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = true)) {
                    PermissionPrompt(request, 1, 2, online = true) { answers += it }
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Waiting for your approval").assertIsDisplayed()
        compose.onNodeWithText("Approval 1 of 2").assertIsDisplayed()

        // Parent Column and options must not be focused or accept keyboard Enter while covered.
        compose.onAllNodes(isFocusable()).fetchSemanticsNodes().forEach { node ->
            assertTrue("covered permission tree node must not be focused", node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false }.not())
        }
        compose.onRoot().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.Enter)
        }
        compose.waitForIdle()
        assertEquals(emptyList<PermissionAnswer>(), answers)

        // Uncovering allows clicking the option.
        covered = false
        compose.waitForIdle()
        compose.onNodeWithText("Yes, allow").performClick()
        assertEquals(listOf(PermissionAnswer("proceed_once")), answers)
    }

    /** S10 review-2 warning 3: a covered AskUserExitSheet scrim cannot focus or dismiss. */
    @Test
    fun coveredAskUserExitSheetScrimIgnoresFocusAndDismissal() {
        var stays = 0
        var aborts = 0
        var covered by mutableStateOf(true)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(LocalSurfaceFocus provides SurfaceFocus(covered = covered, autoFocusApprovals = false)) {
                    AskUserExitSheet(visible = true, onStay = { stays++ }, onAbort = { aborts++ })
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Exit AskUser?").assertIsDisplayed()
        compose.onNodeWithText("Cancel (Stay)").assertIsNotFocused()

        // Click on the top scrim area (well above the bottom sheet) and buttons while covered.
        compose.onRoot().performClick()
        compose.onNodeWithText("Cancel (Stay)").performClick()
        compose.onNodeWithText("Abort Message").performClick()
        compose.runOnUiThread { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.waitForIdle()
        assertEquals(0, stays)
        assertEquals(0, aborts)

        // Once uncovered, Stay works.
        covered = false
        compose.waitForIdle()
        compose.onNodeWithText("Cancel (Stay)").performClick()
        assertEquals(1, stays)
    }

    @Test
    fun modelPickerEffortBarChangesReasoningEffort() {
        val model = ModelInfo("m1", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "medium", tokenMultiplier = 0.06)
        val picked = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                Column {
                    PickerContent(
                        picker = ComposerPicker.Model,
                        settings = SessionSettings(model.id, "medium"),
                        models = listOf(model),
                        skills = emptyList(),
                        mcpServers = emptyList(),
                        onModel = {},
                        onAutonomy = {},
                        onMode = {},
                        onEffort = { picked += it },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("Effort").assertIsDisplayed()
        compose.onNodeWithContentDescription("Effort: Medium").performClick()
        assertEquals(listOf("high"), picked)
    }

    @Test
    fun composerPlusButtonOpensMenuSheetAndTogglesSpecMode() {
        val (daemon, chat) = readyChat()
        compose.setContent { FactoryTheme { ChatScreen(chat, "Fix queued discard", onBack = {}, machineName = "dev-workstation") } }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Spec Mode").assertIsDisplayed()
        compose.onNodeWithText("Add photos").assertIsDisplayed()
        compose.onNodeWithText("Add files").assertIsDisplayed()
        compose.onNodeWithText("Take a photo").assertIsDisplayed()

        compose.onNodeWithText("Spec Mode").performClick()
        val mode = runBlocking {
            withTimeout(5_000) {
                while (daemon.calls.none { it.first == "daemon.update_session_settings" && "interactionMode" in it.second }) delay(10)
                daemon.calls.first { it.first == "daemon.update_session_settings" && "interactionMode" in it.second }.second.getValue("interactionMode").jsonPrimitive.content
            }
        }
        assertEquals("spec", mode)
    }

    @Test
    fun topBarTitleOpensSessionPanelSheetAndChangesRowOpensChangesPanel() {
        val (_, chat) = readyChat()
        compose.setContent { FactoryTheme { ChatScreen(chat, "Fix queued discard", onBack = {}, machineName = "dev-workstation") } }
        compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        compose.waitForIdle()

        compose.onNodeWithText("Fix the build").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("ENVIRONMENT").assertIsDisplayed()
        compose.onNodeWithText("dev-workstation").assertIsDisplayed()
        compose.onNodeWithText("fix-queued-discard").assertIsDisplayed()
        compose.onNodeWithText("Changes").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Uncommitted", substring = true).assertIsDisplayed()
    }

    @Test
    fun copyAsMarkdownCopiesTranscriptToClipboard() {
        val transcript = """[
            {"id":"u1","role":"user","content":[{"type":"text","text":"Find the queue bug"}]},
            {"id":"a1","role":"assistant","content":[{"type":"text","text":"Found it in Stop handling."}]}
        ]"""
        val (_, chat) = readyChat(transcript = transcript)
        runBlocking { chat.state.await { it.items.size >= 2 } }
        compose.setContent { FactoryTheme { ChatScreen(chat, "Fix queued discard", onBack = {}, machineName = "dev-workstation") } }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Session menu").performClick()
        compose.onNodeWithText("Copy as Markdown").performClick()
        val clipboard = ApplicationProvider.getApplicationContext<Context>().getSystemService(ClipboardManager::class.java)
        compose.waitUntil(5_000) {
            val text = clipboard.primaryClip?.getItemAt(0)?.text?.toString().orEmpty()
            text.contains("# Fix the build") && text.contains("Find the queue bug") && text.contains("Found it in Stop handling.")
        }
    }

    @Test
    fun machineProjectPickerFiltersAndAddsCustomProject() {
        val local = MachineUi(Machine(MachineId("m-local"), "Local", Kind.BYOM, "", "", listOf("/home/dev/Projects/anDroid", "/workspace/forge"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val cloud = MachineUi(Machine(MachineId("m-cloud"), "Cloud", Kind.MANAGED, "", "", listOf("/workspace/nebula"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val pickedMachines = mutableListOf<MachineId>()
        val pickedProjects = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                BottomSheet(visible = true, onDismiss = {}) {
                    MachineProjectPicker(
                        machines = listOf(local, cloud),
                        selectedMachineId = local.machine.id,
                        projects = local.machine.repoDirs,
                        selectedProject = "/home/dev/Projects/anDroid",
                        onSelectMachine = { pickedMachines += it.machine.id },
                        onSelectProject = { pickedProjects += it },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("~/Projects").assertIsDisplayed()
        compose.onNodeWithText("/workspace").assertIsDisplayed()
        compose.onNodeWithText("Cloud").performClick()
        assertEquals(listOf(MachineId("m-cloud")), pickedMachines)

        compose.onNode(hasSetTextAction()).performTextInput("forge")
        compose.onNode(hasText("forge") and !hasSetTextAction()).performClick()
        assertEquals(listOf("/workspace/forge"), pickedProjects)

        compose.onNodeWithText("Add new project").performScrollTo().performClick()
        compose.onAllNodes(hasSetTextAction())[1].performScrollTo().performTextInput("/workspace/custom-app")
        compose.onNode(hasText("Save") and hasClickAction()).performScrollTo().performClick()
        assertEquals(listOf("/workspace/forge", "/workspace/custom-app"), pickedProjects)
    }

    @Test
    fun machineProjectPickerDisambiguatesCollidingShortParentsAndMatchesShortFullPath() {
        val local = MachineUi(
            Machine(
                MachineId("m-local"),
                "Local",
                Kind.BYOM,
                "",
                "",
                listOf("/home/alice/Projects/app", "/home/bob/Projects/app", "/home/dev/Projects/anDroid"),
                null,
                ConnectionMode.RELAY,
            ),
            MachineStatus.Online,
        )
        val pickedProjects = mutableListOf<String>()
        compose.setContent {
            FactoryTheme {
                BottomSheet(visible = true, onDismiss = {}) {
                    MachineProjectPicker(
                        machines = listOf(local),
                        selectedMachineId = local.machine.id,
                        projects = local.machine.repoDirs,
                        selectedProject = "/home/dev/Projects/anDroid",
                        onSelectMachine = {},
                        onSelectProject = { pickedProjects += it },
                    )
                }
            }
        }
        compose.waitForIdle()
        compose.onNodeWithText("/home/alice/Projects").assertIsDisplayed()
        compose.onNodeWithText("/home/bob/Projects").assertIsDisplayed()
        compose.onNodeWithText("~/Projects").assertIsDisplayed()

        compose.onNode(hasSetTextAction()).performTextInput("~/Projects/anDroid")
        compose.waitForIdle()
        compose.onAllNodesWithText("/home/alice/Projects").assertCountEquals(0)
        compose.onAllNodesWithText("/home/bob/Projects").assertCountEquals(0)
        compose.onNodeWithText("anDroid").performClick()
        assertEquals(listOf("/home/dev/Projects/anDroid"), pickedProjects)
    }

    @Test
    fun setReasoningEffortValidatesAndSendsDaemonUpdate() {
        val (daemon, chat) = readyChat()
        chat.setReasoningEffort("low")
        runBlocking {
            kotlinx.coroutines.withTimeout(5_000) {
                while (daemon.calls.none { it.first == "daemon.update_session_settings" }) kotlinx.coroutines.delay(10)
            }
        }
        val sent = daemon.calls.filter { it.first == "daemon.update_session_settings" }
        assertEquals(1, sent.size)
        assertEquals(SESSION, sent.first().second["sessionId"]?.toString()?.trim('"'))
        assertEquals("low", sent.first().second["reasoningEffort"]?.toString()?.trim('"'))

        // Same effort and unsupported effort must be ignored without extra RPCs.
        chat.setReasoningEffort("low")
        chat.setReasoningEffort("unsupported-tier")
        assertEquals(1, daemon.calls.count { it.first == "daemon.update_session_settings" })
    }

    @Test
    fun effortBarTapAndContinuousDragSelectEveryStep() {
        val models = listOf(
            ModelInfo("glm-5-3-flash", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", listOf("low", "medium", "high"), "low"),
        )
        val picked = mutableListOf<String>()
        var currentEffort by mutableStateOf("low")
        compose.setContent {
            FactoryTheme {
                Column {
                    PickerContent(
                        picker = ComposerPicker.Model,
                        settings = SessionSettings("glm-5-3-flash", currentEffort),
                        models = models,
                        skills = emptyList(),
                        mcpServers = emptyList(),
                        onModel = {},
                        onAutonomy = {},
                        onMode = {},
                        onEffort = {
                            picked += it
                            currentEffort = it
                        },
                    )
                }
            }
        }
        val track = compose.onNodeWithTag(EFFORT_TRACK_TAG)
        // Single continuous drag from low -> medium -> high even as currentEffort updates optimistically.
        track.performTouchInput {
            down(androidx.compose.ui.geometry.Offset(left + 2f, centerY))
            moveTo(androidx.compose.ui.geometry.Offset(centerX, centerY))
            moveTo(androidx.compose.ui.geometry.Offset(right - 2f, centerY))
            up()
        }
        compose.waitForIdle()
        assertEquals(listOf("medium", "high"), picked)

        // Tap start, middle, end to verify tap math independently.
        picked.clear()
        track.performTouchInput { click(androidx.compose.ui.geometry.Offset(left + 2f, centerY)) }
        compose.waitForIdle()
        track.performTouchInput { click(androidx.compose.ui.geometry.Offset(centerX, centerY)) }
        compose.waitForIdle()
        track.performTouchInput { click(androidx.compose.ui.geometry.Offset(right - 2f, centerY)) }
        compose.waitForIdle()
        assertEquals(listOf("low", "medium", "high"), picked)
    }

    @Test
    fun copyAsMarkdownBlockedWhenTranscriptEmptyAndCapsOversizedText() {
        val (_, chat) = readyChat(transcript = "[]")
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Empty session", onBack = {}, machineName = "dev-workstation") }
        }
        compose.onNodeWithContentDescription("Session menu").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("No messages to copy yet").assertIsDisplayed()

        // Oversized text is capped cleanly below Android's Binder transaction limit.
        val huge = "a".repeat(300_000)
        val safe = clipSafeText(huge)
        assertTrue(safe.length <= 250_000)
        assertTrue(safe.endsWith("...(truncated for clipboard)"))
    }

    @Test
    fun takePhotoWithoutCameraAppDoesNotCrashAndReadsFullResTempFile() {
        val (_, chat) = readyChat()
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Camera check", onBack = {}, machineName = "dev-workstation") }
        }
        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.waitForIdle()
        // Robolectric has no camera activity registered; tapping Take a photo must not throw.
        compose.onNodeWithText("Take a photo").performClick()
        compose.waitForIdle()

        val temp = java.io.File.createTempFile("r4-camera-", ".jpg").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val picked = cameraPhotoToPickedFile(temp)
        assertEquals(4L, picked.size)
        assertEquals(4, picked.read().size)
        temp.delete()

        // Oversized (>5 MiB) camera captures rejected before read() are still deleted via release.
        val oversized = java.io.File.createTempFile("r4-camera-big-", ".jpg").apply {
            java.io.RandomAccessFile(this, "rw").use { it.setLength(MAX_ATTACHMENT_BYTES + 1024L) }
        }
        chat.attachLater({ listOf(cameraPhotoToPickedFile(oversized)) }, release = { oversized.delete() })
        runBlocking {
            kotlinx.coroutines.withTimeout(5_000) {
                while (oversized.exists()) kotlinx.coroutines.delay(10)
            }
        }
        assertTrue(!oversized.exists())
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w640dp-h400dp-xxhdpi")
    fun shortLandscapeScreenWithChangesChipAndQueuedMessagesKeepsPreviewAndChoicesReachable() {
        val (daemon, chat) = readyChat(
            loadExtra = ""","cwd":"/workspace/anDroid","queuedMessages":[{"id":"q-1","text":"Follow up after approval"}]""",
        )
        daemon.request(
            "perm-short-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[
                {"toolUse":{"id":"t1","name":"Execute","input":{"summary":"Run unit tests","command":"./gradlew :app:testDebugUnitTest"}},"confirmationType":"exec","details":{"impactLevel":"medium"}},
                {"toolUse":{"id":"t2","name":"Edit","input":{"file_path":"app/src/main/kotlin/dev/parthd/android/chat/ChatScreen.kt"}},"confirmationType":"edit","details":{"impactLevel":"low","filePath":"app/src/main/kotlin/dev/parthd/android/chat/ChatScreen.kt"}}
            ],"options":[
                {"label":"Yes, allow","value":"proceed_once"},
                {"label":"Yes, and always allow low impact commands","value":"proceed_auto_run_low"},
                {"label":"No, cancel","value":"cancel"}
            ]}""",
        )
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() && it.queued.isNotEmpty() } }
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Short screen approval", onBack = {}, machineName = "dev-workstation") }
        }
        compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        compose.waitForIdle()
        compose.onNodeWithText("Run unit tests").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("Yes, allow").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No, cancel").performScrollTo().assertIsDisplayed().performClick()
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w640dp-h400dp-xxhdpi")
    fun shortWindowArrowNavigationRevealsOffscreenApprovalChoiceBeforeEnter() {
        val (daemon, chat) = readyChat(
            loadExtra = ""","cwd":"/workspace/anDroid","queuedMessages":[{"id":"q-1","text":"Follow up after approval"}]""",
        )
        daemon.request(
            "perm-short-keys",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[
                {"toolUse":{"id":"t1","name":"Execute","input":{"summary":"Run first verification step","command":"./gradlew :app:testDebugUnitTest --tests dev.parthd.android.chat.R4SessionUiTest"}},"confirmationType":"exec","details":{"impactLevel":"medium"}},
                {"toolUse":{"id":"t2","name":"Execute","input":{"summary":"Run second verification step","command":"./gradlew :app:lintRelease"}},"confirmationType":"exec","details":{"impactLevel":"medium"}},
                {"toolUse":{"id":"t3","name":"Edit","input":{"file_path":"app/src/main/kotlin/dev/parthd/android/chat/Approvals.kt"}},"confirmationType":"edit","details":{"impactLevel":"low","filePath":"app/src/main/kotlin/dev/parthd/android/chat/Approvals.kt"}}
            ],"options":[
                {"label":"Yes, allow","value":"proceed_once"},
                {"label":"Yes, and always allow low impact commands","value":"proceed_auto_run_low"},
                {"label":"No, cancel","value":"cancel"}
            ]}""",
        )
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() && it.queued.isNotEmpty() } }
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Short screen keys", onBack = {}, machineName = "dev-workstation") }
        }
        compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        compose.waitForIdle()

        // Scroll up to the first tool preview so the final option is below the fold.
        compose.onNodeWithText("Run first verification step").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText("No, cancel").assertIsNotDisplayed()

        // Arrow navigation brings the newly highlighted choice into view before Enter submits it.
        compose.onRoot().performKeyInput {
            pressKey(Key.DirectionDown)
            pressKey(Key.DirectionDown)
        }
        compose.waitForIdle()
        compose.onNodeWithText("No, cancel").assertIsDisplayed()

        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        val response = daemon.responses.poll(5, java.util.concurrent.TimeUnit.SECONDS)!!
        assertEquals("cancel", response.getValue("result").jsonObject.getValue("selectedOption").jsonPrimitive.content)
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w340dp-h720dp-xxhdpi")
    fun narrowSpecModeComposerWithExtraHighAndDraftKeepsModelPickerReachable() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf(
                "daemon.load_session" to """{"session":{"messages":[],"title":"Narrow composer","cwd":"/workspace/anDroid"},"settings":{"modelId":"claude-opus-5-5","reasoningEffort":"xhigh","interactionMode":"spec","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}}""",
                "daemon.list_models" to """{"models":[{"id":"claude-opus-5-5","displayName":"Claude Opus 5.5","shortDisplayName":"Opus 5.5","modelProvider":"anthropic","supportedReasoningEfforts":["low","medium","high","xhigh"],"defaultReasoningEffort":"high"}]}""",
            ),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.models.await { it.isNotEmpty() }
            chat.state.await { it.settings != null }
        }
        daemon.notify("""{"type":"droid_working_state_changed","newState":"thinking"}""")
        runBlocking { chat.state.await { it.working } }
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Narrow composer", onBack = {}, machineName = "dev-workstation") }
        }
        compose.onNode(hasSetTextAction()).performTextInput("follow-up")
        compose.waitForIdle()
        val modelBox = compose.onNode(hasContentDescription("Model: Opus 5.5")).assertIsDisplayed().getBoundsInRoot()
        val effortBox = compose.onNode(hasContentDescription("Reasoning Level: Extra High")).assertIsDisplayed().getBoundsInRoot()
        assertTrue("Model picker target too narrow: ${modelBox.right - modelBox.left}", (modelBox.right - modelBox.left).value >= 24f)
        assertTrue("Effort target too narrow: ${effortBox.right - effortBox.left}", (effortBox.right - effortBox.left).value >= 20f)
        compose.onNode(hasContentDescription("Model: Opus 5.5")).performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Search Models").assertIsDisplayed()
    }

    @Test
    fun pendingApprovalKeepsStatusLineQueuedCountAndControls() {
        val (daemon, chat) = readyChat(
            loadExtra = ""","cwd":"/workspace/anDroid","queuedMessages":[{"id":"q-1","text":"next prompt"}]""",
        )
        daemon.notify("""{"type":"droid_working_state_changed","newState":"waiting_for_user_input"}""")
        daemon.request(
            "perm-status-1",
            "daemon.request_permission",
            """{"sessionId":"$SESSION","toolUses":[{"toolUse":{"id":"t1","name":"Execute","input":{"command":"ls"}},"confirmationType":"exec"}],"options":[{"label":"Yes, allow","value":"proceed_once"},{"label":"No, cancel","value":"cancel"}]}""",
        )
        runBlocking { chat.state.await { it.pendingPermissions.isNotEmpty() && it.queued.isNotEmpty() } }
        compose.setContent {
            FactoryTheme { ChatScreen(chat, "Status line check", onBack = {}, machineName = "dev-workstation") }
        }
        compose.waitForIdle()
        compose.onNodeWithText("1 message queued").assertIsDisplayed()
        compose.onNode(hasContentDescription("Model:", substring = true)).assertIsDisplayed()
    }

    @Test
    fun composerMenuSheetDisablesSpecWhenNotReadyAndHidesItInMissionMode() {
        val toggles = mutableListOf<Boolean>()
        var settings by mutableStateOf(SessionSettings("glm-5-3-flash", "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"))
        compose.setContent {
            FactoryTheme {
                Column {
                    ComposerMenuSheet(
                        settings = settings,
                        mcpServers = null,
                        skills = emptyList(),
                        ready = false,
                        onOpenPicker = {},
                        onToggleSpec = { toggles += it },
                        onAddPhotos = {},
                        onAddFiles = {},
                        onTakePhoto = {},
                    )
                }
            }
        }
        compose.onNodeWithText("Spec Mode").performClick()
        compose.waitForIdle()
        assertEquals(emptyList<Boolean>(), toggles)

        settings = settings.copy(interactionMode = dev.parthd.android.missions.MODE_MISSION)
        compose.waitForIdle()
        assertEquals(0, compose.onAllNodes(hasText("Spec Mode")).fetchSemanticsNodes().size)
    }

    @Test
    fun coveringFocusedPermissionClearsFocusAndUncoveringRestoresOnlyWithoutCompetingFocus() {
        fun makeRequest(id: String) = PermissionRequest(
            SESSION,
            id,
            listOf(ToolConfirmation(ToolUse("t1", "Execute", JsonObject(mapOf("command" to JsonPrimitive("ls")))), "execute", ConfirmationDetails("execute", impactLevel = "low"))),
            listOf(PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")), PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel"))),
        )
        val answers = mutableListOf<PermissionAnswer>()
        var request by mutableStateOf(makeRequest("p-restore"))
        var covered by mutableStateOf(false)
        var siblingFocused by mutableStateOf(false)
        compose.setContent {
            FactoryTheme {
                CompositionLocalProvider(
                    LocalSurfaceFocus provides SurfaceFocus(
                        covered = covered,
                        autoFocusApprovals = true,
                        siblingFocused = siblingFocused,
                    ),
                ) {
                    PermissionPrompt(request, 1, 1, online = true) { answers += it }
                }
            }
        }
        compose.waitForIdle()
        assertTrue(
            "PermissionOptions should start focused",
            compose.onAllNodes(isFocusable()).fetchSemanticsNodes().any { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false } },
        )

        // Covering clears focus and blocks Enter.
        covered = true
        compose.waitForIdle()
        compose.onAllNodes(isFocusable()).fetchSemanticsNodes().forEach { node ->
            assertTrue("covered permission must clear focus", !node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false })
        }
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(emptyList<PermissionAnswer>(), answers)

        // Uncovering with NO competing focus restores focus so Enter approves.
        covered = false
        compose.waitForIdle()
        assertTrue(
            "uncovering without competing focus should restore focus",
            compose.onAllNodes(isFocusable()).fetchSemanticsNodes().any { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false } },
        )
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(listOf(PermissionAnswer("proceed_once")), answers)

        // Fresh prompt: cover, then uncover WITH a competing focused sibling -> must NOT steal focus.
        answers.clear()
        request = makeRequest("p-compete")
        compose.waitForIdle()
        assertTrue(
            "fresh prompt should auto-focus",
            compose.onAllNodes(isFocusable()).fetchSemanticsNodes().any { it.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false } },
        )
        covered = true
        compose.waitForIdle()
        siblingFocused = true
        covered = false
        compose.waitForIdle()
        compose.onAllNodes(isFocusable()).fetchSemanticsNodes().forEach { node ->
            assertTrue("uncovering with competing focus must not steal focus", !node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false })
        }
        compose.onRoot().performKeyInput { pressKey(Key.Enter) }
        compose.waitForIdle()
        assertEquals(emptyList<PermissionAnswer>(), answers)

        // Dropping sibling focus later must not retroactively steal focus either.
        siblingFocused = false
        compose.waitForIdle()
        compose.onAllNodes(isFocusable()).fetchSemanticsNodes().forEach { node ->
            assertTrue("clearing sibling focus later must not retroactively restore", !node.config.getOrElse(androidx.compose.ui.semantics.SemanticsProperties.Focused) { false })
        }
    }

    @Test
    fun composerMenuSheetLaunchesPhotoPickerDocumentPickerAndCameraContracts() {
        val (_, chat) = readyChat()
        val launched = mutableListOf<Pair<ActivityResultContract<*, *>, Any?>>()
        val registry = object : ActivityResultRegistry() {
            override fun <I : Any?, O : Any?> onLaunch(
                requestCode: Int,
                contract: ActivityResultContract<I, O>,
                input: I,
                options: ActivityOptionsCompat?,
            ) {
                launched += contract to input
                when (contract) {
                    is ActivityResultContracts.PickMultipleVisualMedia -> dispatchResult(requestCode, emptyList<Uri>())
                    is ActivityResultContracts.OpenMultipleDocuments -> dispatchResult(requestCode, emptyList<Uri>())
                    is ActivityResultContracts.TakePicture -> dispatchResult(requestCode, false)
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner {
            override val activityResultRegistry: ActivityResultRegistry = registry
        }
        compose.setContent {
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                FactoryTheme { ChatScreen(chat, "Attach contracts", onBack = {}, machineName = "dev-workstation") }
            }
        }
        compose.waitForIdle()

        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Add photos").performClick()
        compose.waitForIdle()
        assertTrue("Expected PickMultipleVisualMedia launch", launched.last().first is ActivityResultContracts.PickMultipleVisualMedia)
        assertEquals(
            ActivityResultContracts.PickVisualMedia.ImageOnly,
            (launched.last().second as PickVisualMediaRequest).mediaType,
        )

        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Add files").performClick()
        compose.waitForIdle()
        assertTrue("Expected OpenMultipleDocuments launch", launched.last().first is ActivityResultContracts.OpenMultipleDocuments)
        assertEquals(
            listOf(DocumentKind.Pdf.mediaType, DocumentKind.Text.mediaType),
            (launched.last().second as Array<*>).toList(),
        )

        compose.onNodeWithContentDescription("Attach file").performClick()
        compose.waitForIdle()
        compose.onNodeWithText("Take a photo").performClick()
        compose.waitForIdle()
        assertTrue("Expected TakePicture launch", launched.last().first is ActivityResultContracts.TakePicture)
        assertTrue("Expected FileProvider Uri", launched.last().second is Uri)
    }

    @Test
    @org.robolectric.annotation.Config(qualifiers = "w360dp-h800dp-xxhdpi")
    fun changesChipKeepsReviewSingleLineAndBoundedAtLargeFontScales() {
        var fontScale by mutableStateOf(1.5f)
        var reviews = 0
        val diff = GitDiff(
            diff = "",
            branch = "main",
            baseBranch = "main",
            unstagedFiles = listOf(
                GitDiffFile("app/A.kt", 60, 20, "modified"),
                GitDiffFile("app/B.kt", 48, 17, "modified"),
                GitDiffFile("app/C.kt", 20, 10, "modified"),
            ),
            unstagedTotalAdditions = 128,
            unstagedTotalDeletions = 47,
        )
        compose.setContent {
            CompositionLocalProvider(LocalDensity provides Density(LocalDensity.current.density, fontScale)) {
                FactoryTheme(dark = true) {
                    Box(Modifier.width(328.dp).testTag("chip-host")) {
                        ChangesChip(diff) { reviews++ }
                    }
                }
            }
        }
        for (scale in listOf(1.5f, 2.0f)) {
            fontScale = scale
            compose.waitForIdle()
            val chipBounds = compose.onNodeWithTag("chip-host").getUnclippedBoundsInRoot()
            val review = compose.onNodeWithText("Review", useUnmergedTree = true).assertIsDisplayed()
            val reviewLayouts = mutableListOf<TextLayoutResult>()
            review.fetchSemanticsNode().config[SemanticsActions.GetTextLayoutResult].action?.invoke(reviewLayouts)
            val reviewLayout = reviewLayouts.single()
            val reviewBounds = review.getUnclippedBoundsInRoot()
            assertEquals("Review must stay on one line at ${scale}x", 1, reviewLayout.lineCount)
            assertTrue("Review must not ellipsize at ${scale}x", !reviewLayout.isLineEllipsized(0))
            assertTrue(
                "Review glyphs clipped at ${scale}x: lineRight=${reviewLayout.getLineRight(0)} width=${reviewLayout.size.width}",
                reviewLayout.getLineRight(0) <= reviewLayout.size.width + 1f,
            )
            assertTrue(
                "Review clipped horizontally at ${scale}x: $reviewBounds vs $chipBounds",
                reviewBounds.right <= chipBounds.right,
            )
            assertTrue(
                "Review overflowed chip vertically at ${scale}x: $reviewBounds vs $chipBounds",
                reviewBounds.bottom <= chipBounds.bottom,
            )
            val maxChipHeight = if (scale >= 2.0f) 150f else 110f
            assertTrue(
                "ChangesChip grew unbounded at ${scale}x: height=${chipBounds.bottom - chipBounds.top}",
                (chipBounds.bottom - chipBounds.top).value <= maxChipHeight,
            )
        }
        compose.onNodeWithText("Review").performClick()
        assertEquals(1, reviews)
    }
}
