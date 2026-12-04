package dev.parthd.android

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.AuthState
import dev.parthd.android.auth.Credential
import dev.parthd.android.auth.WorkOsAuth
import dev.parthd.android.chat.ActivitySpillTracker
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.PANEL_DRAFTS_DIR
import dev.parthd.android.chat.PanelDraftSpills
import dev.parthd.android.chat.SessionExit
import dev.parthd.android.chat.onNewSession
import dev.parthd.android.chat.rewindGate
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.debug.export.ExportIntents
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.Account
import dev.parthd.android.home.AccountSheet
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.ExportRows
import dev.parthd.android.home.Sidebar
import dev.parthd.android.home.connectionOf
import dev.parthd.android.inbox.InboxScreen
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineStatus
import dev.parthd.android.machines.MachineUi
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.missions.MissionScreen
import dev.parthd.android.missions.MissionsScreen
import dev.parthd.android.missions.MissionsState
import dev.parthd.android.missions.NewMissionSheet
import dev.parthd.android.missions.NewMissionState
import dev.parthd.android.notify.Notifier
import dev.parthd.android.sessions.SessionKey
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.recentCwds
import dev.parthd.android.settings.AppTheme
import dev.parthd.android.settings.AppearanceScreen
import dev.parthd.android.settings.GeneralScreen
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.settings.openNotificationSettings
import dev.parthd.android.signin.SignInScreen
import dev.parthd.android.workstreams.WorkstreamScreen
import dev.parthd.android.workstreams.collectShown
import dev.parthd.android.workstreams.machineOf
import dev.parthd.android.workstreams.reachOf
import dev.parthd.android.workstreams.sidebarWorkstreams
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow

class MainActivity : ComponentActivity() {
    // Denied still exports: the sink then fails with a message that says what to allow.
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        (application as AnDroidApp).exportLogs()
    }

    // Refused, the app still works; only the background notifications stay silent.
    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    /** A session a notification asked to open, until the screen opens it. */
    private val requestedSession = MutableStateFlow<OpenSession?>(null)
    private var spillTracker: ActivitySpillTracker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val spillDir = File(noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillTracker = ActivitySpillTracker.forActivity(this, spillDir)
        reconcileTasks(spillDir)
        // A recreated Activity already shows what its first intent asked for.
        if (savedInstanceState == null) {
            requestedSession.value = sessionFrom(intent)
        }
        val app = application as AnDroidApp
        val exporter = app.exporter
        setContent {
            val settings by app.settings.state.collectAsStateWithLifecycle()
            // Nothing draws until the stored presets are read, so a picked theme never shows Midnight's screens first.
            // Until then the launch window shows the static theme's page color, which Android draws before any app code runs.
            val appSettings = settings ?: return@setContent
            val dark = isSystemInDarkTheme()
            AppTheme(appSettings, dark) {
                val authState by app.auth.state.collectAsStateWithLifecycle()
                val activeSession by app.session.collectAsStateWithLifecycle()
                val session = activeSession
                val signedIn = authState as? AuthState.SignedIn
                if (session != null && signedIn != null) {
                    key(session.accountId) {
                    val machines by session.machines.machines.collectAsStateWithLifecycle()
                    val loaded by session.machines.loaded.collectAsStateWithLifecycle()
                    val notice by session.machines.notice.collectAsStateWithLifecycle()
                    val sheets = rememberSaveable(saver = HomeSheets.Saver) { HomeSheets() }
                    val sidebar = rememberSaveable(saver = SidebarState.Saver) { SidebarState() }
                    val openMachine = sheets.machineId
                    val exportState by exporter.state.collectAsStateWithLifecycle()
                    var exportOpenUnhandled by rememberSaveable { mutableStateOf(false) }
                    val onExport = {
                        exportOpenUnhandled = false
                        if (needsStoragePermission()) {
                            storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                        } else {
                            app.exportLogs()
                        }
                    }
                    val onShareExport = { done: ExportState.Done ->
                        try {
                            startActivity(ExportIntents.shareIntent(done.contentUri))
                        } catch (e: ActivityNotFoundException) {
                            exportOpenUnhandled = true
                        }
                    }
                    val onOpenExport = { done: ExportState.Done ->
                        try {
                            startActivity(ExportIntents.openIntent(done.contentUri))
                        } catch (e: ActivityNotFoundException) {
                            exportOpenUnhandled = true
                        }
                    }
                    val onDismissExport = {
                        exportOpenUnhandled = false
                        exporter.dismiss()
                    }
                    val sessions by session.unread.state.collectAsStateWithLifecycle()
                    val myTaskId = taskId.coerceAtLeast(0)
                    var stack by rememberSaveable(stateSaver = NavStack.Saver) { mutableStateOf(NavStack()) }
                    // Every move goes through here, so a screen that leaves the stack also ends its chat or search.
                    val navigate = { next: NavStack -> stack = stack.moveTo(next, { m, s -> session.chats.close(m, s, myTaskId) }, session.search::clear) }
                    val close = { screen: Screen -> navigate(stack.close(screen)) }
                    // What a sidebar tap asked for while the open session asks about an unsaved edit.
                    var homeTap by rememberSaveable(stateSaver = NavStack.Saver) { mutableStateOf(NavStack()) }
                    var homeTapHeld by rememberSaveable { mutableStateOf(false) }
                    val fromHome = { screen: Screen? ->
                        sidebar.closeDrawer()
                        session.chats.openFromHome(stack, screen, taskId = myTaskId, hold = {
                            homeTap = stack.fromHome(it)
                            homeTapHeld = true
                        }, navigate = navigate)
                    }
                    val logOut = {
                        session.chats.logOut(
                            stack,
                            sidebar,
                            navigate,
                            onCleanupFailed = {
                                Toast.makeText(this@MainActivity, R.string.home_log_out_cleanup_failed, Toast.LENGTH_LONG).show()
                            },
                            taskId = myTaskId,
                            signOut = app::signOut,
                        )
                    }
                    val requested by requestedSession.collectAsStateWithLifecycle()
                    LaunchedEffect(requested) {
                        val target = requested ?: return@LaunchedEffect
                        requestedSession.value = null
                        session.chats.openInPlace((stack.top as? Screen.Session)?.open, target, taskId = myTaskId) { navigate(stack.showSession(it)) }
                    }
                    LaunchedEffect(Unit) { askForNotifications() }
                    // Keeps the New session screen's draft and the list screens' scroll while a screen covers them.
                    val saved = rememberSaveableStateHolder()
                    val turns by session.chats.turns.collectAsStateWithLifecycle()
                    val startedSession by session.chats.created.collectAsStateWithLifecycle()
                    val newSessionDefaults by session.chats.defaults.collectAsStateWithLifecycle()
                    val legacyOverrides by session.chats.legacy.byMachine.collectAsStateWithLifecycle()
                    val sessionsUpdatedAt by session.sessions.updatedAt.collectAsStateWithLifecycle()
                    val refreshing by session.sessions.refreshing.collectAsStateWithLifecycle()
                    // Bumped on each opening of Mission Control, so it starts at the newest mission.
                    var missionsEntry by rememberSaveable { mutableIntStateOf(0) }
                    val pending by session.approvals.pending.collectAsStateWithLifecycle()
                    val ready by session.machines.readyConnections.collectAsStateWithLifecycle()
                    val search by session.search.state.collectAsStateWithLifecycle()
                    // Set when "Start a mission" opened the sheet over a session, to pre-fill its machine and folder.
                    var missionFrom by rememberSaveable(stateSaver = MissionOrigin.Saver) { mutableStateOf<MissionOrigin?>(null) }
                    val missions by session.missions.state.collectAsStateWithLifecycle()
                    val missionsRefreshing by session.missions.refreshing.collectAsStateWithLifecycle()
                    val missionWaits by session.missions.waits.collectAsStateWithLifecycle()
                    val creatingMission by session.newMission.state.collectAsStateWithLifecycle()
                    val folderChecks by session.folders.known.collectAsStateWithLifecycle()
                    // A sheet a sidebar tap replaces is dismissed as Back would dismiss it.
                    val showSheet = { sheet: HomeSheet ->
                        if (sheets.show(sheet) == HomeSheet.NewMission && creatingMission !is NewMissionState.Starting) session.newMission.acknowledge()
                    }
                    val loadedSessions = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
                    val suggested = { ui: MachineUi -> (recentCwds(loadedSessions, ui.machine.id) + ui.machine.repoDirs).distinct() }
                    // A folder not checked yet stays suggested; only one its machine reports missing goes.
                    val folders = { ui: MachineUi -> suggested(ui).filter { folderChecks[ui.machine.id to it] != false } }
                    val checkFolders = { ui: MachineUi -> session.folders.check(ui.machine.id, suggested(ui)) }
                    LaunchedEffect(creatingMission) {
                        (creatingMission as? NewMissionState.Created)?.let {
                            session.newMission.acknowledge()
                            val created = OpenSession(it.machineId, it.sessionId, "")
                            val landing = missionLanding(sheets.open == HomeSheet.NewMission, missionFrom, stack.session)
                            missionsEntry++
                            when (landing) {
                                MissionLanding.ListOnly -> session.missions.refresh()
                                // The origin's ChatScreen lands the mission through onLeave once its unsaved-edit prompt lets it go.
                                MissionLanding.OpenAndCloseOrigin -> stack.session?.let { origin ->
                                    if (session.chats.mayLeave(origin, SessionExit.Open(created.machineId, created.sessionId, mission = true), taskId = myTaskId)) {
                                        navigate(stack.pop().landMission(created))
                                    }
                                }
                                MissionLanding.Open -> navigate(stack.landMission(created))
                            }
                            if (landing != MissionLanding.ListOnly) {
                                sheets.close(HomeSheet.NewMission)
                                missionFrom = null
                            }
                        }
                    }
                    val sheetOpen = sheets.open != null
                    LaunchedEffect(startedSession) {
                        startedSession?.let {
                            session.chats.acknowledge(it)
                            val made = OpenSession(it.machineId, it.sessionId, "")
                            session.chats.landNewSession(stack.top == null, (stack.top as? Screen.Session)?.open, made, list = session.sessions::refresh, taskId = myTaskId) { navigate(stack.showSession(it)) }
                        }
                    }
                    val account = Account(accountName(signedIn.credential))
                    val connection = connectionOf(machines, loaded)
                    ReportOnScreen(session.unread, stack.session?.let { SessionKey(it.machineId, it.sessionId) })
                    val online = machines.filter { it.status == MachineStatus.Online }
                    AdaptiveNav(
                        stack = stack,
                        sidebarState = sidebar,
                        onBack = { navigate(stack.pop()) },
                        sidebar = { toggle ->
                            Sidebar(
                                sessions = sessions,
                                account = account,
                                connection = connection,
                                inboxCount = pending.size,
                                onToggle = toggle,
                                onNewSession = { fromHome(null) },
                                onSearch = { fromHome(Screen.AllSessions) },
                                onMissions = {
                                    missionsEntry++
                                    fromHome(Screen.Missions)
                                },
                                onInbox = { fromHome(Screen.Inbox) },
                                onSession = { fromHome(Screen.Session(OpenSession(it.machineId, it.id, it.title))) },
                                onAccount = { showSheet(HomeSheet.Account) },
                                onSettings = { fromHome(Screen.Settings) },
                                selected = { row -> stack.session?.let { it.machineId == row.machineId && it.sessionId == row.id } == true },
                                refreshing = refreshing,
                                onRefresh = {
                                    session.machines.refresh()
                                    session.sessions.refresh()
                                    session.workstreams.refresh()
                                },
                                workstreams = sidebarWorkstreams(session.workstreams),
                                onWorkstream = { fromHome(Screen.Workstream(it.id, it.title.orEmpty(), machineOf(it.orchestrator, machines)?.machine?.id)) },
                                selectedWorkstream = (stack.top as? Screen.Workstream)?.id,
                            )
                        },
                        home = {
                            saved.SaveableStateProvider("new session") {
                                NewSessionScreen(
                                    machines = online,
                                    folders = folders,
                                    defaults = { machineId -> newSessionDefaults[machineId] },
                                    onLoadDefaults = session.chats::loadDefaults,
                                    turn = turns.onNewSession(),
                                    onStart = session.chats::create,
                                    onCheckFolders = checkFolders,
                                    legacyOverrides = { machineId -> legacyOverrides[machineId] },
                                    onKeepLegacy = session.chats::keepLegacy,
                                    notices = startNotices(creatingMission, sheets.open),
                                    // The sheet keeps the failure and the draft, so Start again can still resend an unsent goal.
                                    onOpenNotice = { sheets.show(HomeSheet.NewMission) },
                                    turns = turns,
                                    onDiscardTurn = session.chats::discardTurn,
                                    onRetryUnknown = session.chats::retryUnknown,
                                )
                            }
                        },
                        screen = { screen ->
                            when (screen) {
                                is Screen.Session -> {
                                    val current = screen.open
                                    val liveTitle = loadedSessions.firstOrNull { it.machineId == current.machineId && it.id == current.sessionId }?.title
                                    LifecycleStartEffect(current.machineId) {
                                        val stop = session.machines.keepAwake(current.machineId)
                                        onStopOrDispose { stop() }
                                    }
                                    key(current.machineId, current.sessionId) {
                                        val controller = session.chats.open(current.machineId, current.sessionId, myTaskId)
                                        ChatScreen(
                                            controller = controller,
                                            fallbackTitle = liveTitle ?: current.title.ifEmpty { null },
                                            onBack = { close(screen) },
                                            onStartMission = {
                                                if (creatingMission is NewMissionState.Failed) session.newMission.acknowledge()
                                                missionFrom = MissionOrigin(current.machineId, current.sessionId, controller.state.value.cwd)
                                                showSheet(HomeSheet.NewMission)
                                            },
                                            onOpenSession = { forked -> navigate(stack.showSession(current.onSameMachine(forked))) },
                                            machineName = machines.firstOrNull { it.machine.id == current.machineId }?.machine?.name,
                                            onArchived = {
                                                close(screen)
                                                session.sessions.refresh()
                                            },
                                            onSpecHandoff = { handoff -> navigate(stack.showSession(current.onSameMachine(handoff.sessionId))) },
                                            onLeave = { exit ->
                                                val target = OpenSession(exit.machineId, exit.sessionId, "")
                                                navigate(if (exit.mission) stack.close(screen).landMission(target) else stack.showSession(target))
                                            },
                                            onHome = {
                                                if (homeTapHeld) {
                                                    homeTapHeld = false
                                                    navigate(homeTap)
                                                }
                                            },
                                            onLogOut = logOut,
                                            onRewound = { rewound ->
                                                session.chats.rewound(current.machineId, current.sessionId, rewound, myTaskId)
                                                navigate(stack.showSession(current.onSameMachine(rewound.sessionId)))
                                                session.sessions.refresh()
                                            },
                                            rewindGate = rewindGate(sessions, SessionKey(current.machineId, current.sessionId)),
                                        )
                                    }
                                }
                                is Screen.Mission -> {
                                    val mission = screen.open
                                    val listed = (missions as? MissionsState.Loaded)?.missions?.firstOrNull { it.machineId == mission.machineId && it.sessionId == mission.sessionId }
                                    LifecycleStartEffect(mission) {
                                        val hide = session.missions.show()
                                        val stop = session.machines.keepAwake(mission.machineId)
                                        onStopOrDispose {
                                            hide()
                                            stop()
                                        }
                                    }
                                    key(mission.machineId, mission.sessionId) {
                                        MissionScreen(
                                            controller = session.chats.open(mission.machineId, mission.sessionId, myTaskId),
                                            listed = listed,
                                            fallbackTitle = mission.title.ifEmpty { null },
                                            waitOf = { worker -> missionWaits[mission.machineId to worker] },
                                            onBack = { close(screen) },
                                            onOpenWorker = { navigate(stack.push(Screen.Session(OpenSession(mission.machineId, it.sessionId, it.name)))) },
                                            controls = remember { session.missions.controls(mission.machineId, mission.sessionId) },
                                            onOpenSession = { navigate(stack.push(Screen.Session(mission.onSameMachine(it)))) },
                                        )
                                    }
                                }
                                Screen.Missions -> saved.SaveableStateProvider("missions") {
                                    LifecycleStartEffect(Unit) {
                                        val hide = session.missions.show()
                                        onStopOrDispose { hide() }
                                    }
                                    MissionsScreen(
                                        state = missions,
                                        onBack = { close(screen) },
                                        onMission = { navigate(stack.push(Screen.Mission(OpenSession(it.machineId, it.sessionId, it.title)))) },
                                        onNewMission = {
                                            if (creatingMission is NewMissionState.Failed) session.newMission.acknowledge()
                                            missionFrom = null
                                            showSheet(HomeSheet.NewMission)
                                        },
                                        canStart = online.isNotEmpty(),
                                        refreshing = missionsRefreshing,
                                        onRefresh = session.missions::refresh,
                                        entry = missionsEntry,
                                    )
                                }
                                Screen.AllSessions -> saved.SaveableStateProvider("all sessions") {
                                    AllSessionsScreen(
                                        sessions = sessions,
                                        machines = machines,
                                        search = search,
                                        onSearch = session.search::search,
                                        onRetry = session.search::retry,
                                        onBack = { close(screen) },
                                        onOpen = { machineId, sessionId, title -> navigate(stack.push(Screen.Session(OpenSession(machineId, sessionId, title)))) },
                                    )
                                }
                                Screen.Inbox -> saved.SaveableStateProvider("inbox") {
                                    InboxScreen(
                                        pending = pending,
                                        titleOf = { request -> loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title },
                                        machineNameOf = { id -> machines.firstOrNull { it.machine.id == id }?.machine?.name },
                                        online = { id -> id in ready },
                                        onBack = { close(screen) },
                                        onOpen = { request ->
                                            val title = loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title
                                            navigate(stack.push(Screen.Session(OpenSession(request.machineId, request.sessionId, title.orEmpty()))))
                                        },
                                        onAnswerPermission = { request, answer -> session.approvals.answer(request.machineId, request.requestId, answer) },
                                        onAnswerQuestion = { request, answer -> session.approvals.answer(request.machineId, request.requestId, answer) },
                                    )
                                }
                                // Saved by id, so an agent's session opened over the workstream comes back to its tab and draft.
                                is Screen.Workstream -> saved.SaveableStateProvider("workstream ${screen.id}") {
                                    val workstreams = session.workstreams.collectShown()
                                    // Opened before the machine list answered, the route learns the orchestrator's machine later, so its chat opens and ends with it.
                                    val found = (workstreams as? CloudState.Loaded)?.value?.firstOrNull { it.id == screen.id }?.let { machineOf(it.orchestrator, machines)?.machine?.id }
                                    if (screen.machineId == null && found != null) LaunchedEffect(found) { navigate(stack.learned(screen.copy(machineId = found))) }
                                    WorkstreamScreen(
                                        state = workstreams,
                                        id = screen.id,
                                        fallbackTitle = screen.title,
                                        reachOf = { reachOf(it, machines) },
                                        chatMachine = screen.machineId,
                                        onBack = { close(screen) },
                                        onOpen = { navigate(stack.push(Screen.Session(it))) },
                                        orchestratorChat = { machineId ->
                                            LifecycleStartEffect(machineId) {
                                                val stop = session.machines.keepAwake(machineId)
                                                onStopOrDispose { stop() }
                                            }
                                            ChatScreen(
                                                session.chats.open(machineId, screen.id, myTaskId),
                                                screen.title.ifEmpty { null },
                                                onBack = { close(screen) },
                                                embedded = true,
                                                onOpenSession = { forked -> navigate(stack.push(Screen.Session(OpenSession(machineId, forked.sessionId, forked.title)))) },
                                            )
                                        },
                                    )
                                }
                                Screen.Settings -> saved.SaveableStateProvider("settings") {
                                    SettingsScreen(
                                        account = account,
                                        connection = connection,
                                        settings = appSettings,
                                        dark = dark,
                                        onGeneral = { navigate(stack.push(Screen.SettingsGeneral)) },
                                        onAppearance = { navigate(stack.push(Screen.SettingsAppearance)) },
                                        onNotifications = ::showNotificationSettings,
                                        onOpenWeb = { openInCustomTab(it) },
                                        onDisableDynamicLoadingStatuses = app.settings::setDisableDynamicLoadingStatuses,
                                        exportRows = { ExportRows(exportState, exportOpenUnhandled, shown = !sheetOpen, onExport, onShareExport, onOpenExport, onDismissExport) },
                                        onBack = { close(screen) },
                                    )
                                }
                                Screen.SettingsGeneral -> {
                                    val sessionDefaults by session.sessionDefaults.state.collectAsStateWithLifecycle()
                                    GeneralScreen(
                                        account = account,
                                        machines = machines,
                                        online = ready.keys,
                                        defaults = sessionDefaults,
                                        onLoad = session.sessionDefaults::load,
                                        onWrite = session.sessionDefaults::write,
                                        onBack = { close(screen) },
                                    )
                                }
                                Screen.SettingsAppearance -> AppearanceScreen(
                                    settings = appSettings,
                                    dark = dark,
                                    onPickPreset = { app.settings.pickPreset(it, dark) },
                                    onBack = { close(screen) },
                                )
                            }
                        },
                        overlayShown = sheetOpen,
                        overlay = {
                            AccountSheet(
                                visible = sheets.open == HomeSheet.Account,
                                onDismiss = { sheets.close(HomeSheet.Account) },
                                account = account,
                                connection = connection,
                                machines = machines,
                                loaded = loaded,
                                notice = notice,
                                onMachine = { showSheet(HomeSheet.Machine(it)) },
                                onWake = session.machines::wake,
                                onRetry = {
                                    session.machines.dismissNotice()
                                    session.machines.refresh()
                                },
                                exportState = exportState,
                                exportOpenUnhandled = exportOpenUnhandled,
                                onExport = onExport,
                                onShareExport = onShareExport,
                                onOpenExport = onOpenExport,
                                onDismissExport = onDismissExport,
                                onShareDiagnostics = { shareDiagnostics(ExportIntents.diagnosticsIssueUrl(app.facts)) },
                                onSettings = {
                                    sheets.close(HomeSheet.Account)
                                    fromHome(Screen.Settings)
                                },
                                onLogOut = {
                                    sheets.close(HomeSheet.Account)
                                    logOut()
                                },
                                updatedAt = sessionsUpdatedAt,
                            )
                            MachineSheet(
                                machine = machines.firstOrNull { it.machine.id == openMachine },
                                prefs = openMachine?.let(session.machines::prefsFor) ?: MachinePrefs(),
                                endpoint = openMachine?.let(session.machines::endpointOf),
                                onSave = { prefs -> openMachine?.let { session.machines.savePrefs(it, prefs) } },
                                onDismiss = { openMachine?.let { sheets.close(HomeSheet.Machine(it)) } },
                            )
                            // Drawn here rather than in its screen, so a tap in the docked sidebar beside it keeps the form.
                            NewMissionSheet(
                                visible = sheets.open == HomeSheet.NewMission,
                                machines = online,
                                folders = folders,
                                state = creatingMission,
                                onStart = session.newMission::start,
                                onProceed = session.newMission::proceed,
                                onBackToForm = session.newMission::acknowledge,
                                onDismiss = {
                                    if (creatingMission !is NewMissionState.Starting) session.newMission.acknowledge()
                                    sheets.close(HomeSheet.NewMission)
                                },
                                initialMachineId = missionFrom?.machineId,
                                initialFolder = missionFrom?.cwd,
                                onCheckFolders = checkFolders,
                            )
                        },
                    )
                    }
                } else {
                    SignInScreen(
                        state = if (authState is AuthState.SignedIn) AuthState.SignedOut else authState,
                        onSignInWithFactory = app.auth::signInWithFactory,
                        onSubmitApiKey = app.auth::signInWithApiKey,
                        onOpenBrowser = ::openInCustomTab,
                        onCancel = app.auth::cancel,
                    )
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        spillTracker?.recordTaskState()
        reconcileTasks(File(noBackupFilesDir, PANEL_DRAFTS_DIR))
    }

    override fun onDestroy() {
        val tracker = spillTracker
        val closingTask = isFinishing && (tracker?.wasTaskRoot ?: isTaskRoot)
        val myTaskId = tracker?.taskId ?: taskId.coerceAtLeast(0)
        super.onDestroy()
        if (closingTask && myTaskId !in ActivitySpillTracker.liveTaskIds()) {
            (application as AnDroidApp).session.value?.chats?.closeTask(myTaskId)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        sessionFrom(intent)?.let { requestedSession.value = it }
    }

    private fun sessionFrom(intent: Intent?): OpenSession? {
        val machineId = intent?.getStringExtra(Notifier.EXTRA_MACHINE) ?: return null
        val sessionId = intent.getStringExtra(Notifier.EXTRA_SESSION) ?: return null
        return OpenSession(machineId, sessionId, "")
    }

    private fun reconcileTasks(spillDir: File) {
        val manager = getSystemService(ActivityManager::class.java) ?: return
        val appTasks = runCatching { manager.appTasks }.getOrNull() ?: return
        val amLive = appTasks.mapNotNull { runCatching { PanelDraftSpills.recentTaskId(it.taskInfo) }.getOrNull() }.toSet()
        val liveTasks = amLive + ActivitySpillTracker.liveTaskIds()
        PanelDraftSpills.pruneDetachedTasks(liveTasks)
        (application as AnDroidApp).session.value?.chats?.retainTasks(liveTasks)
        val unloaded = liveTasks - ActivitySpillTracker.liveRootTaskIds()
        PanelDraftSpills.reapUnreferencedSpillsAsync(spillDir, unloaded)
    }

    /** Once per install, the first time the signed-in app shows. Android shows the prompt at most twice anyway. */
    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences(NOTIFICATION_PREFS, MODE_PRIVATE)
        if (prefs.getBoolean(ASKED, false)) return
        prefs.edit { putBoolean(ASKED, true) }
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    /** Below API 29 the export goes to public Downloads, which needs the runtime storage grant. */
    private fun needsStoragePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    private fun shareDiagnostics(url: String) {
        if (openInCustomTab(url)) return
        getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText(getString(R.string.share_diagnostics), url))
        Toast.makeText(this, R.string.share_diagnostics_no_browser, Toast.LENGTH_LONG).show()
    }

    private fun showNotificationSettings() {
        if (!openNotificationSettings()) Toast.makeText(this, R.string.settings_notifications_unavailable, Toast.LENGTH_LONG).show()
    }

    private fun openInCustomTab(url: String): Boolean = try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, url.toUri())
        true
    } catch (e: ActivityNotFoundException) {
        false
    }

    private companion object {
        const val NOTIFICATION_PREFS = "notifications"
        const val ASKED = "asked"
    }
}

/**
 * Tells [unread] which session is on screen, and that none is once this leaves the composition, so a
 * destroyed Activity keeps no session read. A recreated one reports its restored screen again.
 */
@Composable
internal fun ReportOnScreen(unread: UnreadSessions, key: SessionKey?) {
    DisposableEffect(unread, key) {
        unread.view(key)
        onDispose { unread.view(null) }
    }
}

/** The session "Start a mission" was picked in, whose machine and folder the New Mission sheet starts with. */
internal data class MissionOrigin(val machineId: String, val sessionId: String, val cwd: String?) {
    companion object {
        val Saver = Saver<MissionOrigin?, ArrayList<String?>>(
            save = { it?.let { origin -> arrayListOf(origin.machineId, origin.sessionId, origin.cwd) } },
            restore = { MissionOrigin(it[0]!!, it[1]!!, it[2]) },
        )
    }
}

/** The session on screen. Saved across rotation and process death as three strings. */
internal data class OpenSession(val machineId: String, val sessionId: String, val title: String) {
    companion object {
        val Saver = Saver<OpenSession?, ArrayList<String>>(
            save = { it?.let { open -> arrayListOf(open.machineId, open.sessionId, open.title) } },
            restore = { OpenSession(it[0], it[1], it[2]) },
        )
    }
}

internal fun OpenSession.onSameMachine(sessionId: String) = OpenSession(machineId, sessionId, "")

internal fun OpenSession.onSameMachine(forked: Forked) = OpenSession(machineId, forked.sessionId, forked.title)

/** Whether [session] may give way to [exit] now. If not, its unsaved-edit prompt holds [exit] and the screen takes it later. */
internal fun ChatSessions.mayLeave(session: OpenSession, exit: SessionExit, taskId: Int = 0): Boolean =
    open(session.machineId, session.sessionId, taskId).filesFor(taskId).requestLeave(exit)

/** Opens [target] in place of [current], once [current] may go. [show] moves the stack, which ends [current]'s chat. */
internal fun ChatSessions.openInPlace(current: OpenSession?, target: OpenSession, taskId: Int = 0, show: (OpenSession) -> Unit) {
    if (current?.machineId == target.machineId && current.sessionId == target.sessionId) return
    if (current != null && !mayLeave(current, SessionExit.Open(target.machineId, target.sessionId), taskId)) return
    show(target)
}

/**
 * A tap in the sidebar, for [screen] or, when null, the New session screen. It replaces the open session, which first asks
 * about an unsaved file edit; [hold] keeps the tap until the session's ChatScreen takes it through `onHome`.
 */
internal fun ChatSessions.openFromHome(stack: NavStack, screen: Screen?, hold: (Screen?) -> Unit, navigate: (NavStack) -> Unit, taskId: Int = 0) {
    val next = stack.fromHome(screen)
    val session = (stack.top as? Screen.Session)?.open
    // A tap on the session already open only drops the screens under it, so its edit stays.
    val stays = (screen as? Screen.Session)?.open?.let { it.machineId == session?.machineId && it.sessionId == session.sessionId } == true
    if (session != null && !stays && !mayLeave(session, SessionExit.Home, taskId)) hold(screen) else navigate(next)
}

/**
 * The account sheet's Log out. An open session first asks about an unsaved file edit, and its ChatScreen logs out
 * through `onLogOut` once it may go. The drawer closes first, since that prompt draws under it. The empty stack ends every
 * chat on it, which signing out would otherwise leave open.
 */
internal fun ChatSessions.logOut(
    stack: NavStack,
    sidebar: SidebarState,
    navigate: (NavStack) -> Unit,
    onCleanupFailed: () -> Unit = {},
    taskId: Int = 0,
    signOut: () -> Boolean,
) {
    sidebar.closeDrawer()
    val session = (stack.top as? Screen.Session)?.open
    if (session != null && !mayLeave(session, SessionExit.LogOut, taskId)) return
    if (!signOut()) {
        onCleanupFailed()
        return
    }
    navigate(NavStack())
}

/**
 * A session New session made opens in place of [current], once [current] may go. One started from a New session screen that
 * was left while it started is only listed.
 */
internal fun ChatSessions.landNewSession(startShown: Boolean, current: OpenSession?, created: OpenSession, list: () -> Unit, taskId: Int = 0, show: (OpenSession) -> Unit) {
    if (startShown) openInPlace(current, created, taskId, show) else list()
}

/** A New Mission start that ended while its sheet was closed, shown on the New session screen until the sheet opens again. */
sealed interface StartNotice {
    data class MissionFailed(val message: String) : StartNotice

    data object MissionNotReady : StartNotice
}

/** Dismissing a sheet clears its failure, so a failure left with the sheet closed came after the sheet closed. */
internal fun startNotices(mission: NewMissionState, open: HomeSheet?): List<StartNotice> = listOfNotNull(
    when (mission) {
        is NewMissionState.Failed -> StartNotice.MissionFailed(mission.message)
        is NewMissionState.NotReady -> StartNotice.MissionNotReady
        else -> null
    }?.takeIf { open != HomeSheet.NewMission },
)

internal enum class MissionLanding { ListOnly, Open, OpenAndCloseOrigin }

/** Where a created mission leads. One whose sheet was dismissed while it started is only listed. */
internal fun missionLanding(sheetOpen: Boolean, origin: MissionOrigin?, onScreen: OpenSession?): MissionLanding = when {
    !sheetOpen -> MissionLanding.ListOnly
    origin != null && onScreen != null && onScreen.machineId == origin.machineId && onScreen.sessionId == origin.sessionId -> MissionLanding.OpenAndCloseOrigin
    else -> MissionLanding.Open
}

/** The signed-in account's name: the email in a WorkOS token, else a stand-in. An API key names no one. */
@Composable
private fun accountName(credential: Credential): String = when (credential) {
    is Credential.ApiKey -> stringResource(R.string.account_api_key)
    is Credential.WorkOs -> WorkOsAuth.jwtClaim(credential.accessToken, "email") ?: stringResource(R.string.account_factory)
}
