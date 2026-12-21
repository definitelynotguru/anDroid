package dev.parthd.android.screens

import dev.parthd.android.MachineId

import android.app.Application
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.ResolveInfo
import android.speech.RecognizerIntent
import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.width
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.foundation.text.BasicText
import org.junit.Assert.assertTrue
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.unit.LayoutDirection
import kotlin.math.abs
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onLast
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithContentDescription
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import dev.parthd.android.chat.ApprovalsBroker
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatStatus
import dev.parthd.android.chat.Composer
import dev.parthd.android.chat.ComposerPrompt
import dev.parthd.android.chat.DaemonHarness
import dev.parthd.android.chat.LoadingChips
import dev.parthd.android.chat.MODE_NORMAL
import dev.parthd.android.chat.MODE_SPEC
import dev.parthd.android.chat.NEW_SESSION_FOLDER_TAG
import dev.parthd.android.chat.NEW_SESSION_MACHINE_TAG
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.SESSION
import dev.parthd.android.chat.ScriptedDaemon
import dev.parthd.android.chat.SessionDefaults
import dev.parthd.android.chat.SettingsChips
import dev.parthd.android.chat.StatusMode
import dev.parthd.android.chat.await
import dev.parthd.android.Loadable
import dev.parthd.android.chat.changes.ChangesPane
import dev.parthd.android.chat.changes.ChangesState
import dev.parthd.android.chat.changes.DiffContent
import dev.parthd.android.dataOrNull
import dev.parthd.android.chat.changes.scopesOf
import dev.parthd.android.chat.files.FILE_EDITOR_TAG
import dev.parthd.android.chat.files.FILE_SEARCH_TAG
import dev.parthd.android.chat.files.FileView
import dev.parthd.android.chat.files.FilesController
import dev.parthd.android.chat.files.FilesPane
import dev.parthd.android.chat.files.GitMarks
import dev.parthd.android.chat.terminal.TerminalController
import dev.parthd.android.chat.terminal.TerminalPane
import dev.parthd.android.chat.markdown.Markdown
import dev.parthd.android.chat.syntheticCredentials
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.ACCOUNT_FOOTER_TAG
import dev.parthd.android.home.Account
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.Connection
import dev.parthd.android.home.ExportRows
import dev.parthd.android.home.Sidebar
import dev.parthd.android.machines.ConnectionMode
import dev.parthd.android.machines.Kind
import dev.parthd.android.machines.Machine
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.missions.MODE_MISSION
import dev.parthd.android.missions.NewMissionSheet
import dev.parthd.android.missions.NewMissionState
import dev.parthd.android.sessions.ProjectGroup
import dev.parthd.android.sessions.SearchState
import dev.parthd.android.sessions.SessionStatus
import dev.parthd.android.sessions.SessionSummary
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.groupProjects
import dev.parthd.android.settings.AppSettings
import dev.parthd.android.settings.GeneralScreen
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.settings.shownDefaults
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.protocol.DefaultSettings
import dev.parthd.protocol.DefaultsManagement
import dev.parthd.protocol.Managed
import dev.parthd.protocol.GitDiff
import dev.parthd.protocol.GitDiffFile
import dev.parthd.protocol.ModelInfo
import dev.parthd.protocol.PullRequestStatus
import dev.parthd.protocol.SessionRef
import dev.parthd.protocol.SessionSettings
import dev.parthd.protocol.Workstream
import dev.parthd.protocol.NonBlankString
import dev.parthd.protocol.WorkstreamSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonPrimitive
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w640dp-h640dp-xxhdpi")
class LayoutGauntletTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val broker = ApprovalsBroker()
    private val daemons = DaemonHarness(broker)
    private val cleanups = mutableListOf<() -> Unit>()

    private val longModel = ModelInfo(
        id = "claude-opus-4-5-extended",
        displayName = NonBlankString("Claude Opus 4.5 Extended Thinking"),
        shortDisplayName = NonBlankString("Claude Opus 4.5 Extended Thinking"),
        modelProvider = "anthropic",
        supportedReasoningEfforts = listOf("low", "medium", "high"),
        defaultReasoningEffort = "high",
    )

    private val recentFolders = listOf(
        "/home/dev/workspace/service-alpha",
        "/home/dev/workspace/service-beta",
        "/home/dev/workspace/service-gamma",
        "/home/dev/workspace/service-delta",
        "/home/dev/workspace/service-epsilon",
        "/home/dev/workspace/service-zeta",
        "/home/dev/workspace/service-eta",
    )

    private val machines = listOf(
        MachineUi(
            Machine(MachineId("box-1"), "Production Build Workstation East-01", Kind.BYOM, "", "", recentFolders, null, ConnectionMode.RELAY),
            MachineStatus.Online,
        ),
        MachineUi(
            Machine(MachineId("box-2"), "Cloud Runner Secondary West-02", Kind.MANAGED, "", "", listOf("/srv/app"), null, ConnectionMode.RELAY),
            MachineStatus.Online,
        ),
        MachineUi(
            Machine(MachineId("box-3"), "Staging Verification Laptop North-03", Kind.BYOM, "", "", listOf("/work/edge"), null, ConnectionMode.RELAY),
            MachineStatus.Offline,
        ),
    )

    private val account = Account("alexandra.engineering.lead@example.com")

    @Before
    fun registerFakeVoiceRecognizer() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val info = ResolveInfo().apply {
            activityInfo = ActivityInfo().apply {
                packageName = "com.example.voice"
                name = "Recognizer"
                applicationInfo = app.applicationInfo
            }
        }
        val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        shadowOf(app.packageManager).addResolveInfoForIntent(intent, info)
    }

    @After
    fun tearDown() {
        cleanups.asReversed().forEach { it() }
        scope.cancel()
        daemons.close()
    }

    @Test
    fun newSessionScreenPassesGauntlet() {
        val defaults = SessionDefaults(
            SessionSettings(longModel.id, "high", interactionMode = MODE_NORMAL, autonomyLevel = "high"),
            listOf(longModel),
        )
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard + LayoutProfile.NarrowLargeFont,
            content = {
                NewSessionScreen(
                    machines = machines,
                    folders = { it.machine.repoDirs },
                    defaults = { defaults },
                    onLoadDefaults = {},
                    turn = null,
                    onStart = { _, _, _, _, _ -> true },
                )
            },
        ) {
            val composerControls = listOf(
                control("Model", compose.onNode(hasContentDescription("Model: ${longModel.displayName}")), minWidth = 20.dp, minHeight = 39.dp, scrollTo = true),
                control("Reasoning", compose.onNode(hasContentDescription("Reasoning Level: High")), minWidth = 20.dp, minHeight = 39.dp, scrollTo = true),
                control("Autonomy", compose.onNodeWithText("Autonomy"), minWidth = 20.dp, minHeight = 39.dp, scrollTo = true),
                control("Autonomy bars", compose.onNode(hasContentDescription("Autonomy: High (Allow all commands)")), minWidth = 20.dp, minHeight = 39.dp, scrollTo = true),
                control("Mode", compose.onNode(hasContentDescription("Normal Mode")), minWidth = 20.dp, minHeight = 39.dp, scrollTo = true),
                control("Voice", compose.onNode(hasContentDescription("Start voice dictation")), minWidth = 24.dp, minHeight = 39.dp, scrollTo = true),
                control("Send", compose.onNode(hasContentDescription("Send")), minWidth = 24.dp, minHeight = 39.dp, scrollTo = true),
            )
            assertNoRowOverlap(composerControls)

            val placeControls = listOf(
                control("Machine chip", compose.onNodeWithTag(NEW_SESSION_MACHINE_TAG), minWidth = 24.dp, minHeight = 39.dp, scrollTo = true),
                control("Folder chip", compose.onNodeWithTag(NEW_SESSION_FOLDER_TAG), minWidth = 24.dp, minHeight = 39.dp, scrollTo = true),
            )
            assertNoRowOverlap(placeControls)
        }
    }

    @Test
    fun loadingChipsPassGauntlet() {
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard + LayoutProfile.NarrowLargeFont,
            content = {
                Composer(
                    draft = TextFieldState("Waiting for defaults"),
                    prompt = ComposerPrompt.FollowUp,
                    status = StatusMode.Pondering,
                    queued = 0,
                    working = true,
                    block = null,
                    onSend = {},
                    onStop = {},
                    rotatePhrases = false,
                    controls = { LoadingChips() },
                )
            },
        ) {
            val loadingNodes = compose.onAllNodesWithContentDescription("Loading session settings")
            assertEquals("expected two loading chips in ${profile.name}", 2, loadingNodes.fetchSemanticsNodes().size)
            val controls = listOf(
                control("Model loading chip", loadingNodes[0], minWidth = 24.dp, minHeight = 39.dp),
                control("Settings loading chip", loadingNodes[1], minWidth = 36.dp, minHeight = 39.dp),
                control("Voice", compose.onNode(hasContentDescription("Start voice dictation")), minWidth = 24.dp, minHeight = 39.dp),
                control("Stop", compose.onNode(hasContentDescription("Stop agent")), minWidth = 24.dp, minHeight = 39.dp),
                control("Send", compose.onNode(hasContentDescription("Send")), minWidth = 24.dp, minHeight = 39.dp),
            )
            assertNoRowOverlap(controls)
        }
    }

    @Test
    fun sidebarPassesGauntletWithMoreExpanded() {
        val now = System.currentTimeMillis() / 1000
        val workstreams = CloudState.Loaded(
            listOf(
                Workstream(SessionRef("w1", NonBlankString("Refactor Multi-Region Sync Orchestrator"), droidStatus = "working"), listOf(SessionRef("a1", NonBlankString("Worker 1"))), WorkstreamSettings(symbol = "terminal")),
                Workstream(SessionRef("w2", NonBlankString("Audit Keystore Rotation Pipeline"), droidStatus = "idle"), emptyList(), WorkstreamSettings()),
                Workstream(SessionRef("w3", NonBlankString("Migrate Telemetry Storage Schema"), droidStatus = "idle"), emptyList(), WorkstreamSettings()),
                Workstream(SessionRef("w4", NonBlankString("Harden Relay Reconnect Backoff"), droidStatus = "idle"), emptyList(), WorkstreamSettings()),
                Workstream(SessionRef("w5", NonBlankString("Verify Offline Queue Recovery"), droidStatus = "idle"), emptyList(), WorkstreamSettings()),
                Workstream(SessionRef("w6", NonBlankString("Final Workstream Entry"), droidStatus = "idle"), emptyList(), WorkstreamSettings()),
            ),
        )
        val sessions = SessionsState.Loaded(
            listOf(
                ProjectGroup(
                    MachineId("box-1"),
                    "Production Build Workstation East-01",
                    "/home/dev/workspace/service-alpha",
                    "service-alpha",
                    listOf(
                        SessionSummary("s1", MachineId("box-1"), "Fix responsive layout overflow on narrow phones", SessionStatus.Working, "/home/dev/workspace/service-alpha", now - 60),
                        SessionSummary("s2", MachineId("box-1"), "Add parameterized layout gauntlet", SessionStatus.WaitingForYou, "/home/dev/workspace/service-alpha", now - 600),
                    ),
                ),
                ProjectGroup(
                    MachineId("box-2"),
                    "Cloud Runner Secondary West-02",
                    "/srv/app",
                    "app",
                    listOf(
                        SessionSummary("s3", MachineId("box-2"), "Verify release bundle shrinker rules", SessionStatus.Idle, "/srv/app", now - 3600),
                    ),
                ),
            ),
        )

        compose.runLayoutGauntlet(
            content = {
                Sidebar(
                    sessions = sessions,
                    account = account,
                    connection = Connection.One("Production Build Workstation East-01"),
                    inboxCount = 3,
                    onToggle = {},
                    onNewSession = {},
                    onSearch = {},
                    onMissions = {},
                    onInbox = {},
                    onSession = {},
                    onAccount = {},
                    onSettings = {},
                    workstreams = workstreams,
                )
            },
        ) {
            compose.onNodeWithText("More").performClick()
            compose.waitForIdle()

            control("Account footer", compose.onNodeWithTag(ACCOUNT_FOOTER_TAG), minWidth = 120.dp, minHeight = 40.dp)
            val footerControls = listOf(
                control("Account label", compose.onNodeWithText(account.name, useUnmergedTree = true), minWidth = 24.dp, minHeight = 12.dp),
                control("Settings button", compose.onNode(hasContentDescription("Settings")), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(footerControls)

            control("Mission Control nav", compose.onNodeWithText("Mission Control"), minWidth = 40.dp, minHeight = 36.dp, scrollTo = true)
            control("Inbox nav", compose.onNodeWithText("Inbox"), minWidth = 40.dp, minHeight = 36.dp, scrollTo = true)
            control("Last workstream", compose.onNodeWithText("Final Workstream Entry"), minWidth = 40.dp, minHeight = 28.dp, scrollTo = true)
            control("First project session", compose.onNodeWithText("Fix responsive layout overflow on narrow phones"), minWidth = 40.dp, minHeight = 28.dp, scrollTo = true)
            val lazyLists = compose.onAllNodes(hasScrollToIndexAction())
            if (lazyLists.fetchSemanticsNodes().isNotEmpty()) {
                lazyLists[0].performScrollToNode(hasText("Verify release bundle shrinker rules"))
                compose.waitForIdle()
            }
            control("Last project session", compose.onNodeWithText("Verify release bundle shrinker rules"), minWidth = 40.dp, minHeight = 28.dp, scrollTo = true)

            control("Account footer after scroll", compose.onNodeWithTag(ACCOUNT_FOOTER_TAG), minWidth = 120.dp, minHeight = 40.dp)
        }
    }

    private fun assertComposerModePassesGauntlet(mode: String, modeLabel: String) {
        val settings = SessionSettings(longModel.id, "high", interactionMode = mode, autonomyLevel = "high")
        compose.runLayoutGauntlet(
            profiles = LayoutProfile.Standard + LayoutProfile.NarrowLargeFont,
            content = {
                val draft = TextFieldState("Check narrow composer with stop and send active")
                Composer(
                    draft = draft,
                    prompt = ComposerPrompt.FollowUp,
                    status = StatusMode.Pondering,
                    queued = 2,
                    working = true,
                    block = null,
                    onSend = {},
                    onStop = {},
                    rotatePhrases = false,
                    controls = {
                        SettingsChips(
                            settings = settings,
                            models = listOf(longModel),
                            onOpen = {},
                            onCycleEffort = {},
                            onCycleAutonomy = {},
                        )
                    },
                )
            },
        ) {
            val controls = listOf(
                control("Model ($modeLabel)", compose.onNode(hasContentDescription("Model: ${longModel.displayName}")), minWidth = 20.dp, minHeight = 39.dp),
                control("Reasoning ($modeLabel)", compose.onNode(hasContentDescription("Reasoning Level: High")), minWidth = 20.dp, minHeight = 39.dp),
                control("Autonomy ($modeLabel)", compose.onNodeWithText("Autonomy"), minWidth = 20.dp, minHeight = 39.dp),
                control("Autonomy bars ($modeLabel)", compose.onNode(hasContentDescription("Autonomy: High (Allow all commands)")), minWidth = 20.dp, minHeight = 39.dp),
                control("Mode ($modeLabel)", compose.onNode(hasContentDescription(modeLabel)), minWidth = 20.dp, minHeight = 39.dp),
                control("Voice ($modeLabel)", compose.onNode(hasContentDescription("Start voice dictation")), minWidth = 24.dp, minHeight = 39.dp),
                control("Stop ($modeLabel)", compose.onNode(hasContentDescription("Stop agent")), minWidth = 24.dp, minHeight = 39.dp),
                control("Send ($modeLabel)", compose.onNode(hasContentDescription("Send")), minWidth = 24.dp, minHeight = 39.dp),
            )
            assertNoRowOverlap(controls)
        }
    }

    @Test
    fun composerSpecModePassesGauntlet() = assertComposerModePassesGauntlet(MODE_SPEC, "Spec Mode")

    @Test
    fun composerMissionModePassesGauntlet() = assertComposerModePassesGauntlet(MODE_MISSION, "Mission Mode")

    @Test
    fun chatScreenPassesGauntlet() {
        val transcript = """[
            {"id":"u1","role":"user","content":[{"type":"text","text":"Audit the responsive layout across narrow, large-font, short, and RTL windows."}]},
            {"id":"a1","role":"assistant","content":[
              {"type":"text","text":"> | File | Lines |\n> |---|---|\n> | `Sidebar.kt` | 520 |\n\nVerified **layout bounds** cleanly."}
            ]}
        ]"""
        val gitDiff = """{"success":true,"data":{"diff":"","unstagedDiff":"","branch":"main","baseBranch":"main","unstagedFiles":[{"path":"app/Layout.kt","additions":12,"deletions":3,"status":"modified"}],"stagedFiles":[],"untrackedFiles":[]}}"""
        val connection = runBlocking { daemons.connect(ScriptedDaemon(transcript, gitDiff = gitDiff)) }
        val controller = ChatController(
            "box-1",
            SESSION,
            MutableStateFlow(mapOf(MachineId("box-1") to connection)),
            syntheticCredentials,
            broker,
            scope,
        )
        cleanups += { controller.close() }
        runBlocking { controller.status.await { it == ChatStatus.Ready } }
        runBlocking { controller.state.await { it.items.size >= 2 } }

        compose.runLayoutGauntlet(
            content = {
                ChatScreen(controller, "Responsive Layout Audit With A Very Long Session Title", onBack = {})
            },
        ) {
            compose.waitUntil(5_000) { compose.onAllNodesWithText("Review").fetchSemanticsNodes().isNotEmpty() }
            val topBar = listOf(
                control("Chat Back", compose.onNode(hasContentDescription("Back")), minWidth = 36.dp, minHeight = 36.dp),
                control("Review panel", compose.onNodeWithText("Review"), minWidth = 32.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(topBar)
            control("Chat Send", compose.onNode(hasContentDescription("Send")), minWidth = 24.dp, minHeight = 39.dp)
            control("Chat Voice", compose.onNode(hasContentDescription("Start voice dictation")), minWidth = 24.dp, minHeight = 39.dp)
        }
    }

    @Test
    fun markdownWideAndQuotedTablesPassGauntlet() {
        val markdown = """
            ## Responsive Table Check

            | Name | Path | Size | Owner | Description |
            |---|---|---|---|---|
            | ledger.py | pocket_ledger/ledger.py | 5600 B | dev | Core persistence and reporting module for the budget tracker with SQLite storage and monthly summary generation. |
            | cli.py | pocket_ledger/cli.py | 3100 B | dev | Command-line entry point parsing add, list, and report subcommands before formatting the table output. |

            > | File | Lines |
            > |---|---|
            > | `stopwatch.py` | 35 |
            > | `test_stopwatch.py` | 62 |

            > $$\sum_{i=1}^{n} x_i = S$$
        """.trimIndent()

        var page = Color.Unspecified
        var border = Color.Unspecified
        compose.runLayoutGauntlet(
            content = {
                page = FactoryTheme.colors.page
                border = FactoryTheme.colors.borderInner
                Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                    Markdown(markdown, FactoryTheme.type.body.copy(color = FactoryTheme.colors.textPrimary))
                }
            },
        ) {
            val scrollables = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            assertTrue("expected wide table horizontal scroll in ${profile.name}", scrollables.fetchSemanticsNodes().isNotEmpty())
            val wideTableRange = scrollables[0].fetchSemanticsNode().config[SemanticsProperties.HorizontalScrollAxisRange]
            if (profile.width <= 360.dp) {
                assertTrue("wide table should scroll horizontally at ${profile.width} (${profile.name})", wideTableRange.maxValue() > 0f)
            }
            assertHorizontallyInViewport("Wide table container", scrollables[0], minWidth = 100.dp, minHeight = 40.dp)
            if (profile.layoutDirection == LayoutDirection.Rtl && wideTableRange.maxValue() > 0f) {
                val bitmap = scrollables[0].captureToImage().asAndroidBitmap()
                val startEdge = Color(bitmap.getPixel(bitmap.width - 2, bitmap.height / 2))
                val hiddenEdge = Color(bitmap.getPixel(1, 1))
                assertTrue("RTL table start (right) edge should show border, got $startEdge", colorClose(startEdge, border))
                assertTrue("RTL table hidden (left) edge should fade to page, got $hiddenEdge", colorClose(hiddenEdge, page))
            }
            assertHorizontallyInViewport("Quoted table cell", compose.onNodeWithText("35", useUnmergedTree = true), minWidth = 4.dp, minHeight = 8.dp)
            assertHorizontallyInViewport("Quoted filename cell", compose.onNodeWithText("stopwatch.py", useUnmergedTree = true), minWidth = 20.dp, minHeight = 8.dp)
        }
    }

    @Test
    fun allSessionsScreenPassesGauntlet() {
        val now = System.currentTimeMillis() / 1000
        val summaries = listOf(
            SessionSummary("s1", MachineId("box-1"), "Investigate narrow phone chip overflow on session start", SessionStatus.Working, "/home/dev/workspace/service-alpha", now - 30),
            SessionSummary("s2", MachineId("box-2"), "Review database migration rollback steps", SessionStatus.WaitingForYou, "/srv/app", now - 3_600),
            SessionSummary("s3", MachineId("box-1"), "Update Gradle lint rules for Compose", SessionStatus.Unread, "/home/dev/workspace/service-alpha", now - 86_400),
            SessionSummary("s4", MachineId("box-3"), "Archive stale staging build artifacts", SessionStatus.Idle, "/work/edge", now - 900_000),
        )
        val loaded = SessionsState.Loaded(groupProjects(summaries, emptyMap()))

        compose.runLayoutGauntlet(
            content = {
                AllSessionsScreen(
                    sessions = loaded,
                    machines = machines,
                    search = SearchState.Idle,
                    onSearch = { _, _ -> },
                    onRetry = {},
                    onBack = {},
                    onOpen = { _, _, _ -> },
                )
            },
        ) {
            val topControls = listOf(
                control("Search field", compose.onNode(hasSetTextAction()), minWidth = 100.dp, minHeight = 36.dp),
                control("Cancel", compose.onNodeWithText("Cancel"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(topControls)

            val scopeTabs = listOf(
                control("Scope All", compose.onAllNodesWithText("All", substring = true)[0], minWidth = 24.dp, minHeight = 32.dp),
                control("Scope Sessions", compose.onAllNodesWithText("Sessions", substring = true)[0], minWidth = 36.dp, minHeight = 32.dp),
            )
            assertNoRowOverlap(scopeTabs)

            val lookBackControls = listOf(
                control("Look back 7d", compose.onNodeWithText("7d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back 30d", compose.onNodeWithText("30d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back 90d", compose.onNodeWithText("90d"), minWidth = 24.dp, minHeight = 28.dp),
                control("Look back All", compose.onAllNodesWithText("All").onLast(), minWidth = 24.dp, minHeight = 28.dp),
            )
            assertNoRowOverlap(lookBackControls)
        }
    }

    @Test
    fun filesPaneViewerAndEditorPassGauntlet() {
        val deepPath = "src/main/kotlin/dev/example/responsive/DeeplyIndentedResponsiveLayoutCalculator.kt"
        val tabLine = "\t\t\t\tval veryLongConfigurationIdentifier = computeResponsiveLayoutBounds(viewportWidthDp, fontScaleFactor, layoutDirectionMode)"
        val deepSpaceLine = " ".repeat(48) + "val spaceIndentedIdentifier = verifyHangingIndentClampsBeforePushingTextOffScreen(viewportWidthDp, fontScaleFactor)"
        val wrappedLines = listOf(tabLine, deepSpaceLine)
        val deepCode = buildString {
            appendLine("package dev.example.responsive")
            appendLine("fun compute() {")
            appendLine(tabLine)
            appendLine(deepSpaceLine)
            appendLine("}")
        }
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, params ->
                when (method) {
                    "daemon.list_files" -> """{"files":["$deepPath"],"totalFiles":1,"truncated":false}"""
                    "daemon.get_workspace_file_content" -> {
                        val bytes = deepCode.toByteArray().size
                        if (params["metadataOnly"]?.jsonPrimitive?.booleanOrNull == true) {
                            """{"content":"","byteLength":$bytes,"isBinary":false}"""
                        } else {
                            """{"content":${Json.encodeToString(deepCode)},"byteLength":$bytes,"isBinary":false,"fingerprint":"fp-1"}"""
                        }
                    }
                    else -> null
                }
            },
        )
        val connection = runBlocking { daemons.connect(daemon).connection }
        val controller = FilesController(SESSION, { connection }, MutableStateFlow(true), scope)
        cleanups += { controller.close() }
        controller.show(true)
        controller.open(deepPath)
        runBlocking { controller.state.await { it.open?.view is FileView.Text } }

        compose.runLayoutGauntlet(
            content = {
                if (controller.state.value.open?.editing == true) controller.closeEditor()
                FilesPane(controller, GitMarks(emptyList()))
            },
        ) {
            val viewerBar = listOf(
                control("Files back", compose.onNodeWithContentDescription("Back to files"), minWidth = 20.dp, minHeight = 20.dp),
                control("File path", compose.onNodeWithText(deepPath), minWidth = 24.dp, minHeight = 14.dp),
                control("Edit button", compose.onNodeWithText("Edit"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(viewerBar)

            for (line in wrappedLines) {
                val viewerNode = compose.onNodeWithText(line, useUnmergedTree = true)
                assertHorizontallyInViewport("Viewer wrapped code line", viewerNode, minWidth = 100.dp, minHeight = 14.dp)
                val shown = textLayoutOf(viewerNode)
                val viewerWidth = viewerNode.fetchSemanticsNode().size.width
                assertTrue("viewer line did not wrap in ${profile.name}", shown.lineCount > 1)
                assertTrue("viewer line overflowed width in ${profile.name}", !shown.didOverflowWidth)
                for (row in 0 until shown.lineCount) {
                    val rowLeft = shown.getLineLeft(row)
                    val rowRight = shown.getLineRight(row)
                    assertTrue(
                        "viewer row $row [$rowLeft..$rowRight] clipped outside 0..$viewerWidth in ${profile.name}",
                        rowLeft >= -0.5f && rowRight <= viewerWidth + 0.5f,
                    )
                }
                for (row in 1 until shown.lineCount) {
                    val startX = shown.getHorizontalPosition(shown.getLineStart(row), true)
                    assertTrue(
                        "viewer continuation row $row starts at $startX outside 0..$viewerWidth in ${profile.name}",
                        startX >= -0.5f && startX < viewerWidth,
                    )
                }
            }

            compose.onNodeWithText("Edit").performClick()
            compose.waitForIdle()

            val editorBar = listOf(
                control("Cancel edit", compose.onNodeWithText("Cancel"), minWidth = 36.dp, minHeight = 36.dp),
                control("Editor file path", compose.onNodeWithText(deepPath), minWidth = 24.dp, minHeight = 14.dp),
                control("Save edit", compose.onNodeWithText("Save"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(editorBar)
            val editorField = compose.onNodeWithTag(FILE_EDITOR_TAG)
            control("File editor field", editorField, minWidth = 100.dp, minHeight = 100.dp)

            val edited = textLayoutOf(editorField)
            val editorWidth = editorField.fetchSemanticsNode().size.width
            val layoutWidth = edited.size.width
            assertTrue("editor text overflowed width in ${profile.name}", !edited.didOverflowWidth)
            assertTrue("editor layout width $layoutWidth exceeds field width $editorWidth in ${profile.name}", layoutWidth <= editorWidth)
            for (line in wrappedLines) {
                val start = deepCode.indexOf(line)
                val first = edited.getLineForOffset(start)
                val last = edited.getLineForOffset(start + line.length - 1)
                assertTrue("editor line did not wrap in ${profile.name}", last > first)
                for (row in first..last) {
                    val rowLeft = edited.getLineLeft(row)
                    val rowRight = edited.getLineRight(row)
                    assertTrue(
                        "editor row $row [$rowLeft..$rowRight] clipped outside 0..$layoutWidth in ${profile.name}",
                        rowLeft >= -0.5f && rowRight <= layoutWidth + 0.5f,
                    )
                }
                for (row in first + 1..last) {
                    val startX = edited.getHorizontalPosition(edited.getLineStart(row), true)
                    assertTrue(
                        "editor continuation row $row starts at $startX outside 0..$layoutWidth in ${profile.name}",
                        startX >= -0.5f && startX < layoutWidth,
                    )
                }
            }

            controller.closeEditor()
            compose.waitForIdle()
        }
    }

    @Test
    fun changesPanePassesGauntlet() {
        val longPatch = buildString {
            appendLine("diff --git a/app/src/main/kotlin/ResponsiveDiffLayout.kt b/app/src/main/kotlin/ResponsiveDiffLayout.kt")
            appendLine("--- a/app/src/main/kotlin/ResponsiveDiffLayout.kt")
            appendLine("+++ b/app/src/main/kotlin/ResponsiveDiffLayout.kt")
            appendLine("@@ -10,4 +10,26 @@ class ResponsiveDiffLayout {")
            appendLine("     fun measure(width: Int): Int {")
            appendLine("-        return width")
            for (i in 1..22) appendLine("+        val step$i = clampWidth(width, $i)")
            appendLine("         return step22")
            appendLine("     }")
        }
        val diff = GitDiff(
            diff = longPatch,
            branch = "feature/multi-region-diff-viewer-restyle-verification",
            baseBranch = "main",
            defaultBranch = NonBlankString("main"),
            remoteUrl = NonBlankString("git@github.com:factory/app.git"),
            files = listOf(GitDiffFile("app/src/main/kotlin/ResponsiveDiffLayout.kt", 22, 1, "modified")),
            totalAdditions = 22,
            totalDeletions = 1,
            unstagedDiff = longPatch,
            unstagedFiles = listOf(GitDiffFile("app/src/main/kotlin/ResponsiveDiffLayout.kt", 22, 1, "modified")),
            unstagedTotalAdditions = 22,
            unstagedTotalDeletions = 1,
            pullRequestStatus = PullRequestStatus("none"),
        )
        val changesState = ChangesState(body = Loadable.Content(DiffContent.Available(diff, scopesOf(diff))))
        compose.runLayoutGauntlet(
            content = {
                ChangesPane(
                    state = changesState,
                    working = false,
                    onRefresh = {},
                    onCommit = { _, _ -> },
                    onAction = {},
                    onOpenMenu = {},
                )
            },
        ) {
            val branchBar = listOf(
                control("Branch name", compose.onNodeWithText(diff.branch), minWidth = 24.dp, minHeight = 14.dp),
                control("Primary git action", compose.onNodeWithText("Create PR"), minWidth = 40.dp, minHeight = 36.dp),
                control("Git action menu", compose.onNodeWithContentDescription("Select Git action"), minWidth = 32.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(branchBar)

            val summaryBar = listOf(
                control("Scope selector", compose.onNode(SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.DropdownList)), minWidth = 40.dp, minHeight = 36.dp),
                control("Changes overflow", compose.onNodeWithContentDescription("More changes actions"), minWidth = 36.dp, minHeight = 36.dp),
                control("Filter files", compose.onNodeWithContentDescription("Filter changed files"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(summaryBar)

            assertHorizontallyInViewport("Changed file row", compose.onNodeWithText("ResponsiveDiffLayout.kt", substring = true), minWidth = 40.dp, minHeight = 14.dp)

            compose.onNodeWithContentDescription("Filter changed files").performClick()
            compose.waitForIdle()
            control("Clear filter", compose.onNodeWithContentDescription("Clear filter"), minWidth = 44.dp, minHeight = 44.dp)
            compose.onNodeWithContentDescription("Clear filter").performClick()
            compose.waitForIdle()

            compose.onNodeWithContentDescription("More changes actions").performClick()
            compose.waitForIdle()
            compose.onNodeWithText("Commit changes…").performClick()
            compose.waitForIdle()
            control("Commit submit", compose.onNodeWithText("Commit"), minWidth = 40.dp, minHeight = 32.dp, scrollTo = true)
        }
    }

    @Test
    fun filesPaneTreePassesGauntlet() {
        val daemon = ScriptedDaemon(
            "[]",
            answerFor = { method, _ ->
                when (method) {
                    "daemon.list_files" ->
                        """{"files":["README.md","app/build.gradle.kts","src/main/kotlin/dev/example/DeeplyNestedResponsiveTreeEntry.kt",".env.local"],"totalFiles":4,"truncated":false}"""
                    "daemon.search_files" ->
                        """{"files":["README.md"]}"""
                    else -> null
                }
            },
        )
        val connection = runBlocking { daemons.connect(daemon).connection }
        val controller = FilesController(
            SESSION,
            { connection },
            MutableStateFlow(true),
            scope,
            folder = flowOf("/home/dev/workspace/service-alpha-responsive"),
        )
        cleanups += { controller.close() }
        controller.show(true)
        runBlocking { controller.state.await { it.listing.dataOrNull != null } }

        val marks = GitMarks(
            listOf(
                GitDiffFile("README.md", 4, 1, "modified"),
                GitDiffFile("src/main/kotlin/dev/example/DeeplyNestedResponsiveTreeEntry.kt", 12, 0, "added"),
            ),
        )
        compose.runLayoutGauntlet(
            content = { FilesPane(controller, marks) },
        ) {
            val header = listOf(
                control("Project folder", compose.onNodeWithText("service-alpha-responsive"), minWidth = 40.dp, minHeight = 14.dp),
                control("File visibility", compose.onNodeWithContentDescription("File visibility options"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(header)

            control("Files search", compose.onNodeWithTag(FILE_SEARCH_TAG), minWidth = 100.dp, minHeight = 44.dp)
            assertHorizontallyInViewport("README row", compose.onNodeWithText("README.md"), minWidth = 36.dp, minHeight = 14.dp)
            assertHorizontallyInViewport("src folder row", compose.onNodeWithText("src"), minWidth = 20.dp, minHeight = 14.dp)

            compose.onNodeWithTag(FILE_SEARCH_TAG).performTextInput("READ")
            compose.waitForIdle()
            control("Clear search", compose.onNodeWithContentDescription("Clear search"), minWidth = 44.dp, minHeight = 44.dp)
            compose.onNodeWithContentDescription("Clear search").performClick()
            compose.waitForIdle()
        }
    }

    @Test
    fun terminalPanePassesGauntlet() {
        val daemon = ScriptedDaemon(
            "[]",
            answers = mapOf("daemon.list_terminals" to """{"terminals":[]}""", "daemon.create_terminal" to """{"success":true}"""),
        )
        val connection = runBlocking { daemons.connect(daemon) }
        val controller = TerminalController(
            SESSION,
            MutableStateFlow(connection),
            MutableStateFlow(connection),
            scope,
            folder = flowOf("/home/dev/workspace/service-alpha"),
        )

        compose.runLayoutGauntlet(
            content = { TerminalPane(controller, Modifier.fillMaxSize()) },
        ) {
            if (controller.state.value.tabs.isEmpty()) {
                compose.waitUntil(5_000) { compose.onAllNodesWithText("Create new terminal").fetchSemanticsNodes().isNotEmpty() }
                compose.onNodeWithText("Create new terminal").performClick()
                compose.waitUntil(5_000) { controller.state.value.tabs.isNotEmpty() }
                compose.waitForIdle()
            }

            val header = listOf(
                control("Active terminal title", compose.onNodeWithText("Terminal 1"), minWidth = 40.dp, minHeight = 14.dp),
                control("Terminal options", compose.onNodeWithContentDescription("Terminal options"), minWidth = 36.dp, minHeight = 36.dp),
            )
            assertNoRowOverlap(header)

            val visibleKeys = listOf(
                control("Esc key", compose.onNodeWithContentDescription("Esc"), minWidth = 32.dp, minHeight = 32.dp),
                control("Tab key", compose.onNodeWithContentDescription("Tab"), minWidth = 32.dp, minHeight = 32.dp),
                control("Ctrl key", compose.onNodeWithContentDescription("Ctrl"), minWidth = 32.dp, minHeight = 32.dp),
                control("Alt key", compose.onNodeWithContentDescription("Alt"), minWidth = 32.dp, minHeight = 32.dp),
            )
            assertNoRowOverlap(visibleKeys)
            val scrollRows = compose.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.HorizontalScrollAxisRange))
            assertTrue("expected horizontal scroll container for extra keys in ${profile.name}", scrollRows.fetchSemanticsNodes().isNotEmpty())
            assertHorizontallyInViewport("Extra keys scroll strip", scrollRows[0], minWidth = 100.dp, minHeight = 36.dp)
        }
    }

    @Test
    fun newMissionSheetPassesGauntlet() {
        compose.runLayoutGauntlet(
            content = {
                NewMissionSheet(
                    visible = true,
                    machines = machines,
                    folders = { it.machine.repoDirs },
                    state = NewMissionState.Idle,
                    onStart = {},
                    onProceed = {},
                    onBackToForm = {},
                    onDismiss = {},
                )
            },
        ) {
            control("New Mission title", compose.onNodeWithText("New Mission"), minWidth = 40.dp, minHeight = 14.dp)
            val actions = listOf(
                control("Cancel button", compose.onNodeWithText("Cancel"), minWidth = 40.dp, minHeight = 36.dp, scrollTo = true),
                control("Start mission button", compose.onNodeWithText("Start mission"), minWidth = 60.dp, minHeight = 36.dp, scrollTo = true),
            )
            assertNoRowOverlap(actions)
        }
    }

    @Test
    fun settingsScreenPassesGauntlet() {
        compose.runLayoutGauntlet(
            content = {
                SettingsScreen(
                    account = account,
                    connection = Connection.One("Production Build Workstation East-01"),
                    settings = AppSettings(),
                    dark = true,
                    onGeneral = {},
                    onAppearance = {},
                    onNotifications = {},
                    onOpenWeb = {},
                    onDisableDynamicLoadingStatuses = {},
                    exportRows = {
                        ExportRows(ExportState.Idle, exportOpenUnhandled = false, shown = true, {}, {}, {}, {})
                    },
                    onBack = {},
                )
            },
        ) {
            val topBar = listOf(
                control("Settings back", compose.onNode(hasContentDescription("Back")), minWidth = 36.dp, minHeight = 36.dp),
                control("Settings title", compose.onNodeWithText("Settings"), minWidth = 40.dp, minHeight = 14.dp),
            )
            assertNoRowOverlap(topBar)
            control("Account row", compose.onNodeWithText(account.name), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
            control("Appearance row", compose.onNodeWithText("Appearance"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
            control("Notifications row", compose.onNodeWithText("Notifications"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
            control("Manage on the web row", compose.onNodeWithText("Manage on the web"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
        }
    }

    @Test
    fun generalSettingsScreenPassesGauntlet() {
        val loadedDefaults = mapOf(
            MachineId("box-1") to shownDefaults(
                "box-1",
                DefaultSettings(
                    modelId = longModel.id,
                    reasoningEffort = "high",
                    autonomyLevel = "medium",
                    availableAutonomyLevels = listOf("off", "low", "medium", "high"),
                    management = DefaultsManagement(autonomyLevel = Managed(disabled = true, source = "org")),
                ),
                listOf(longModel),
            ),
        )
        compose.runLayoutGauntlet(
            content = {
                GeneralScreen(
                    account = account,
                    machines = machines,
                    online = setOf(MachineId("box-1"), MachineId("box-2")),
                    defaults = loadedDefaults,
                    onLoad = {},
                    onWrite = { _, _ -> },
                    onBack = {},
                )
            },
        ) {
            val topBar = listOf(
                control("General back", compose.onNode(hasContentDescription("Back")), minWidth = 36.dp, minHeight = 36.dp),
                control("General title", compose.onNodeWithText("General"), minWidth = 40.dp, minHeight = 14.dp),
            )
            assertNoRowOverlap(topBar)

            val machineChips = listOf(
                control("Machine chip 1", compose.onNodeWithText(machines[0].machine.name), minWidth = 40.dp, minHeight = 36.dp, scrollTo = true),
                control("Machine chip 2", compose.onNodeWithText(machines[1].machine.name), minWidth = 40.dp, minHeight = 36.dp, scrollTo = true),
            )
            assertNoRowOverlap(machineChips)

            control("Default model", compose.onNodeWithText("Default model"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
            control("Default reasoning", compose.onNodeWithText("Default reasoning level"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
            control("Default autonomy", compose.onNodeWithText("Default autonomy level"), minWidth = 40.dp, minHeight = 14.dp, scrollTo = true)
        }
    }

    @Test
    fun layoutGauntletRejectsOverlappingOverflowingAndClippedControls() {
        compose.runLayoutGauntlet(
            profiles = listOf(LayoutProfile.NarrowPhone),
            content = {
                Box(Modifier.fillMaxSize()) {
                    BasicText("Alpha", Modifier.width(120.dp))
                    BasicText("Beta", Modifier.width(120.dp))
                    BasicText("TooWide", Modifier.requiredWidth(400.dp))
                    Box(Modifier.padding(start = 60.dp).width(40.dp).clipToBounds()) {
                        BasicText("Clipped", Modifier.requiredWidth(120.dp))
                    }
                }
            },
        ) {
            val alpha = control("Alpha", compose.onNodeWithText("Alpha"), minWidth = 10.dp, minHeight = 10.dp)
            val beta = control("Beta", compose.onNodeWithText("Beta"), minWidth = 10.dp, minHeight = 10.dp)
            val overlapFailure = runCatching { assertNoRowOverlap(alpha, beta) }.exceptionOrNull()
            assertTrue("Expected overlap AssertionError, got $overlapFailure", overlapFailure is AssertionError)
            val overflowFailure = runCatching {
                control("TooWide", compose.onNodeWithText("TooWide"), minWidth = 10.dp, minHeight = 10.dp)
            }.exceptionOrNull()
            assertTrue("Expected overflow AssertionError, got $overflowFailure", overflowFailure is AssertionError)
            val clippedFailure = runCatching {
                control("Clipped", compose.onNodeWithText("Clipped"), minWidth = 10.dp, minHeight = 10.dp)
            }.exceptionOrNull()
            assertTrue("Expected intermediate-clip AssertionError, got $clippedFailure", clippedFailure is AssertionError)
        }
    }

    private fun textLayoutOf(node: SemanticsNodeInteraction): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.performSemanticsAction(SemanticsActions.GetTextLayoutResult) { it(results) }
        return results.single()
    }

    private fun colorClose(a: Color, b: Color): Boolean =
        abs(a.red - b.red) < 0.02f && abs(a.green - b.green) < 0.02f && abs(a.blue - b.blue) < 0.02f
}
