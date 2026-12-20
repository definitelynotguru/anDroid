package dev.parthd.android.screens

import dev.parthd.android.RequestKey

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.speech.RecognizerIntent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.await
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.AskUserAnswer
import dev.parthd.protocol.AskUserQuestion
import dev.parthd.protocol.PermissionAnswer
import dev.parthd.protocol.AskUserRequest
import dev.parthd.protocol.ConfirmationDetails
import dev.parthd.protocol.PermissionOption
import dev.parthd.protocol.PermissionRequest
import dev.parthd.protocol.ToolConfirmation
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.ToolUse
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import ru.noties.jlatexmath.JLatexMathAndroid

/** Captures 412x915 phone screenshots for R4 visual review (C, D, E, F, G, H, I, P, Q). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w412dp-h915dp-xxhdpi")
class R4ScreenshotTest {
    @get:Rule val compose = createComposeRule()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val opened = mutableListOf<ChatController>()
    private val outDir = File("build/screenshots/r4")

    @Before
    fun setup() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        JLatexMathAndroid.init(app)
        val info = ResolveInfo().apply { activityInfo = ActivityInfo().apply { packageName = "com.example.voice"; name = "Recognizer"; applicationInfo = app.applicationInfo } }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    @After
    fun tearDown() {
        opened.forEach { it.close() }
        daemons.close()
        scope.cancel()
    }

    private fun sampleChat(): Pair<ScriptedDaemon, ChatController> {
        val transcript = """[
            {"id":"u1","role":"user","content":[{"type":"text","text":"A Stop that fails should still give back the queued drain. Can you find why it gets lost?"}]},
            {"id":"a1","role":"assistant","content":[
                {"type":"tool_use","id":"t1","name":"Read","input":{"file_path":"app/ChatController.kt"}},
                {"type":"tool_use","id":"t2","name":"Read","input":{"file_path":"app/Composer.kt"}},
                {"type":"tool_use","id":"t3","name":"Edit","input":{"file_path":"ChatController.kt","old_str":"a","new_str":"b"}},
                {"type":"tool_use","id":"t4","name":"Execute","input":{"command":"./gradlew :app:testDebugUnitTest"}}
            ]},
            {"id":"r1","role":"user","content":[
                {"type":"tool_result","tool_use_id":"t1","content":"ok"},
                {"type":"tool_result","tool_use_id":"t2","content":"ok"},
                {"type":"tool_result","tool_use_id":"t3","content":"ok"},
                {"type":"tool_result","tool_use_id":"t4","content":"BUILD SUCCESSFUL"}
            ]},
            {"id":"a2","role":"assistant","content":[{"type":"text","text":"Found it. A failed Stop cleared the queue before the socket confirmed the drop, so the drain it held never came back.\n\nI moved the expiry into the attachment's event queue. The drain now returns once, even when the socket drops mid-Stop.\n\n```kotlin\nevents.send(StopExpired(attempt))\n```"}]}
        ]"""
        val models = """{"models":[
            {"id":"glm-5-3-flash","displayName":"GLM-5.3-Flash","shortDisplayName":"GLM-5.3-Flash","modelProvider":"factory","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":0.06},
            {"id":"gemini-4-carbon","displayName":"Gemini 4 Carbon","shortDisplayName":"Gemini 4 Carbon","modelProvider":"google","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":0.8},
            {"id":"gpt-6-1-sol","displayName":"GPT-6.1 Sol","shortDisplayName":"GPT-6.1 Sol","modelProvider":"openai","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":0.8},
            {"id":"opus-5-5","displayName":"Opus 5.5","shortDisplayName":"Opus 5.5","modelProvider":"anthropic","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":1.6},
            {"id":"sonnet-5-5","displayName":"Sonnet 5.5","shortDisplayName":"Sonnet 5.5","modelProvider":"anthropic","supportedReasoningEfforts":["low","medium","high"],"defaultReasoningEffort":"high","tokenMultiplier":0.8}
        ]}"""
        val gitDiff = """{"success":true,"data":{"diff":"","unstagedDiff":"","branch":"fix-queued-discard","baseBranch":"main","unstagedFiles":[{"path":"app/ChatController.kt","additions":31,"deletions":6,"status":"modified"},{"path":"app/Composer.kt","additions":10,"deletions":3,"status":"modified"}],"unstagedTotalAdditions":41,"unstagedTotalDeletions":9,"stagedFiles":[],"untrackedFiles":[]}}"""
        val daemon = ScriptedDaemon(
            transcript,
            skills = """[{"name":"review"},{"name":"commit"},{"name":"verify"}]""",
            gitDiff = gitDiff,
            answers = mapOf(
                "daemon.load_session" to """{"session":{"messages":$transcript,"title":"Fix queued discard on Stop","cwd":"/workspace/anDroid"},"settings":{"modelId":"glm-5-3-flash","reasoningEffort":"high","interactionMode":"auto","autonomyLevel":"high","availableAutonomyLevels":["off","low","medium","high"]}}""",
                "daemon.list_models" to models,
            ),
        ).apply {
            beforeAnswer = { method ->
                if (method == "daemon.load_session") {
                    notify("""{"type":"mcp_status_changed","servers":[{"name":"linear","status":"connected"},{"name":"github","status":"connected"},{"name":"sentry","status":"connected"}]}""")
                }
            }
        }
        val connection = runBlocking { daemons.connect(daemon) }
        val chat = ChatController("box", SESSION, MutableStateFlow(mapOf(MachineId("box") to connection)), syntheticCredentials, broker, scope).also { opened += it }
        runBlocking {
            chat.status.await { it == ChatStatus.Ready }
            chat.models.await { it.size >= 5 }
            chat.state.await { it.settings != null && it.items.isNotEmpty() && it.mcpServers != null }
            chat.skills.await { it != null }
        }
        return daemon to chat
    }

    private fun capture(name: String, dark: Boolean = true, prepare: () -> Unit = {}, content: @androidx.compose.runtime.Composable () -> Unit) {
        compose.setContent {
            FactoryTheme(dark = dark) {
                Box(Modifier.size(412.dp, 915.dp).background(FactoryTheme.colors.page)) { content() }
            }
        }
        compose.waitForIdle()
        prepare()
        compose.waitForIdle()
        compose.saveShot(name, outDir)
    }

    @Test
    fun captureCActiveSessionDark() {
        val (_, chat) = sampleChat()
        capture("C-active-dark", dark = true, prepare = {
            compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun captureCActiveSessionLight() {
        val (_, chat) = sampleChat()
        capture("C-active-light", dark = false, prepare = {
            compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun captureDApprovalPermission() {
        val (_, chat) = sampleChat()
        val req1 = PermissionRequest(
            SESSION,
            "perm-1",
            listOf(
                ToolConfirmation(
                    ToolUse("t-exec", "Execute", JsonObject(mapOf("summary" to JsonPrimitive("Run the unit tests, then push the branch"), "command" to JsonPrimitive("./gradlew :app:testDebugUnitTest && git push origin fix-queued-discard")))),
                    "execute",
                    ConfirmationDetails("execute", impactLevel = "medium"),
                ),
                ToolConfirmation(
                    ToolUse("t-edit", "Edit", JsonObject(mapOf("file_path" to JsonPrimitive("SPEC.md")))),
                    "edit",
                    ConfirmationDetails("edit", impactLevel = "low"),
                ),
            ),
            listOf(
                PermissionOption(NonBlankString("Yes, allow"), NonBlankString("proceed_once")),
                PermissionOption(NonBlankString("Yes, and always allow low impact commands"), NonBlankString("proceed_auto_run_low")),
                PermissionOption(NonBlankString("No, cancel"), NonBlankString("cancel")),
            ),
        )
        val req2 = req1.copy(requestId = "perm-2")
        val t1 = Thread { runBlocking { broker.handlersFor(MachineId("box")).onPermission(req1) } }.apply { start() }
        val t2 = Thread { runBlocking { broker.handlersFor(MachineId("box")).onPermission(req2) } }.apply { start() }
        runBlocking { chat.state.await { it.pendingPermissions.size == 2 } }
        capture("D-approval") {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
        broker.answer(RequestKey(MachineId("box"), "perm-1"), PermissionAnswer("cancel"))
        broker.answer(RequestKey(MachineId("box"), "perm-2"), PermissionAnswer("cancel"))
        t1.join(2_000)
        t2.join(2_000)
    }

    @Test
    fun captureEAskUserQuestion() {
        val (_, chat) = sampleChat()
        val question = AskUserRequest(
            SESSION,
            "ask-1",
            "tool-ask",
            listOf(
                AskUserQuestion(
                    1,
                    "Feedback",
                    "When a Stop fails and the drain comes back, what should the composer show?",
                    listOf("Put the text back in the composer", "Keep it queued and send after the turn", "Show a notice with Restore"),
                ),
                AskUserQuestion(2, "Tests", "Should regression tests run too?", listOf("Yes", "No")),
            ),
        )
        val t = Thread { runBlocking { broker.handlersFor(MachineId("box")).onAskUser(question) } }.apply { start() }
        runBlocking { chat.state.await { it.pendingQuestions.isNotEmpty() } }
        capture("E-askuser") {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
        broker.answer(RequestKey(MachineId("box"), "ask-1"), AskUserAnswer(emptyList(), cancelled = true))
        t.join(2_000)
    }

    @Test
    fun captureFModelPicker() {
        val (_, chat) = sampleChat()
        capture("F-model-picker", prepare = {
            compose.onNodeWithContentDescription("Model: GLM-5.3-Flash").performClick()
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun captureGAutonomySheet() {
        val (_, chat) = sampleChat()
        capture("G-autonomy", prepare = {
            compose.onNodeWithContentDescription("Session settings: Autonomy High, Normal Mode").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Autonomy").performClick()
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun captureHComposerMenu() {
        val (_, chat) = sampleChat()
        capture("H-composer-menu", prepare = {
            compose.onNodeWithContentDescription("Attach file").performClick()
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun capturePSessionPanel() {
        val (_, chat) = sampleChat()
        capture("P-session-panel", prepare = {
            compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
            compose.waitForIdle()
            compose.onNodeWithText("Fix queued discard on Stop").performClick()
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    fun captureQSessionMenu() {
        val (_, chat) = sampleChat()
        capture("Q-session-menu", prepare = {
            compose.onNodeWithContentDescription("Session menu").performClick()
        }) {
            ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
        }
    }

    @Test
    @Config(qualifiers = "w1280dp-h800dp-xhdpi")
    fun captureTabletCActiveSessionLight() {
        val (_, chat) = sampleChat()
        compose.setContent {
            FactoryTheme(dark = false) {
                Box(Modifier.size(1280.dp, 800.dp).background(FactoryTheme.colors.page)) {
                    ChatScreen(chat, "Fix queued discard on Stop", onBack = {}, machineName = "dev-workstation")
                }
            }
        }
        compose.waitUntil(5_000) { chat.changes.state.value.diff != null }
        compose.waitForIdle()
        compose.saveShot("Tablet-C-active-light", outDir)
    }

    @Test
    fun captureIMachineAndProjectSheet() {
        val local = MachineUi(Machine(MachineId("m1"), "Local", Kind.BYOM, "", "", listOf("/workspace/anDroid", "/workspace/anDroid-ref", "/workspace/Nebula", "/workspace/Forge"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val cloud = MachineUi(Machine(MachineId("m2"), "Cloud", Kind.MANAGED, "", "", listOf("/workspace/cloud-app"), null, ConnectionMode.RELAY), MachineStatus.Online)
        val defaults = dev.parthd.android.chat.SessionDefaults(
            dev.parthd.protocol.SessionSettings("glm-5-3-flash", "high", interactionMode = "auto", autonomyLevel = "high", availableAutonomyLevels = listOf("off", "low", "medium", "high")),
            listOf(dev.parthd.protocol.ModelInfo("glm-5-3-flash", NonBlankString("GLM-5.3-Flash"), NonBlankString("GLM-5.3-Flash"), "factory", supportedReasoningEfforts = listOf("low", "medium", "high"), defaultReasoningEffort = "high")),
        )
        capture("I-machine-project", prepare = {
            compose.onNodeWithTag(dev.parthd.android.chat.NEW_SESSION_MACHINE_TAG).performClick()
        }) {
            dev.parthd.android.chat.NewSessionScreen(
                machines = listOf(local, cloud),
                folders = { it.machine.repoDirs },
                defaults = { defaults },
                onLoadDefaults = {},
                turn = null,
                onStart = { _, _, _, _, _ -> true },
            )
        }
    }
}
