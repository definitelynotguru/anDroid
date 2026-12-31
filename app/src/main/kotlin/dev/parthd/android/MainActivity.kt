package dev.parthd.android

import android.Manifest
import android.app.ActivityManager
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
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
import dev.parthd.android.automations.AutomationsScreen
import dev.parthd.android.chat.ActivitySpillTracker
import dev.parthd.android.chat.BindSessionDrafts
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.LocalSessionDraftStore
import dev.parthd.android.chat.Forked
import dev.parthd.android.chat.NewSessionScreen
import dev.parthd.android.chat.PANEL_DRAFTS_DIR
import dev.parthd.android.chat.PanelDraftSpills
import dev.parthd.android.chat.SessionActionError
import dev.parthd.android.chat.onNewSession
import dev.parthd.android.chat.rewindGate
import dev.parthd.android.cloud.CloudState
import dev.parthd.android.debug.export.ExportIntents
import dev.parthd.android.debug.export.ExportState
import dev.parthd.android.home.Account
import dev.parthd.android.home.AccountSheet
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.ExportRows
import dev.parthd.android.home.SearchTarget
import dev.parthd.android.home.SessionRowActionSheet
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
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.sessions.UnreadSessions
import dev.parthd.android.sessions.recentCwds
import dev.parthd.android.settings.AppTheme
import dev.parthd.android.settings.AppearanceScreen
import dev.parthd.android.settings.GeneralScreen
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.settings.openNotificationSettings
import dev.parthd.android.signin.SignInScreen
import dev.parthd.android.ui.components.LocalSurfaceFocus
import dev.parthd.android.ui.theme.FactoryTheme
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

    private val notificationPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    private val requestedSession = MutableStateFlow<OpenSession?>(null)
    private var spillTracker: ActivitySpillTracker? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        applySystemBars((resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES)
        super.onCreate(savedInstanceState)
        val spillDir = File(noBackupFilesDir, PANEL_DRAFTS_DIR)
        spillTracker = ActivitySpillTracker.forActivity(this, spillDir)
        reconcileTasks(spillDir)
        if (savedInstanceState == null) {
            requestedSession.value = sessionFromIntent(intent)
        }
        val app = application as AnDroidApp
        val exporter = app.exporter
        setContent {
            val settings by app.settings.state.collectAsStateWithLifecycle()
            // Nothing draws until the stored presets are read, so a picked theme never shows Midnight's screens first.
            // Until then the launch window shows the static theme's page color, which Android draws before any app code runs.
            val appSettings = settings ?: return@setContent
            val dark = isSystemInDarkTheme()
            val foldPosture = rememberFoldPosture(this@MainActivity)
            AppTheme(appSettings, dark) {
                SyncSystemBars(this@MainActivity)
                CompositionLocalProvider(LocalFoldPosture provides foldPosture) {
                val authState by app.auth.state.collectAsStateWithLifecycle()
                val activeSession by app.session.collectAsStateWithLifecycle()
                val session = activeSession
                val signedIn = authState as? AuthState.SignedIn
                if (session != null && signedIn != null) {
                    key(session.accountId) {
                    BindSessionDrafts(session.drafts, this@MainActivity.savedStateRegistry)
                    CompositionLocalProvider(LocalSessionDraftStore provides session.drafts) {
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
                    val saved = rememberSaveableStateHolder()
                    val router = rememberSaveable(saver = NavRouter.Saver) {
                        NavRouter(
                            initialArchiveEventId = session.chats.archiveEvents.value.lastOrNull()?.id ?: 0L,
                            initialArchiveEventEpoch = session.chats.archiveStreamEpoch,
                        )
                    }
                    SideEffect {
                        router.bind(
                            closeChat = { m, s -> session.chats.close(m.value, s, myTaskId) },
                            clearSearch = {
                                session.search.clear()
                                saved.removeState("all sessions")
                            },
                            onLogOut = app::signOut,
                            onRefreshSessions = session.sessions::refresh,
                            onNavigate = { sheets.clearUnloaded { id -> machines.any { it.machine.id == id } } },
                        )
                    }
                    val fromHome = { screen: Screen? -> router.requestFromHome(screen, sidebar) }
                    val requested by requestedSession.collectAsStateWithLifecycle()
                    LaunchedEffect(requested) {
                        val target = requested ?: return@LaunchedEffect
                        requestedSession.value = null
                        router.requestShowSession(target)
                    }
                    LaunchedEffect(Unit) { askForNotifications() }
                    val turns by session.chats.turns.collectAsStateWithLifecycle()
                    val startedSession by session.chats.created.collectAsStateWithLifecycle()
                    val newSessionDefaults by session.chats.defaults.collectAsStateWithLifecycle()
                    val legacyOverrides by session.chats.legacy.byMachine.collectAsStateWithLifecycle()
                    val sessionsUpdatedAt by session.sessions.updatedAt.collectAsStateWithLifecycle()
                    val refreshing by session.sessions.refreshing.collectAsStateWithLifecycle()
                    var missionsEntry by rememberSaveable { mutableIntStateOf(0) }
                    val pending by session.approvals.pending.collectAsStateWithLifecycle()
                    val ready by session.machines.readyConnections.collectAsStateWithLifecycle()
                    val search by session.search.state.collectAsStateWithLifecycle()
                    var missionFrom by rememberSaveable(stateSaver = MissionOrigin.Saver) { mutableStateOf<MissionOrigin?>(null) }
                    val missions by session.missions.state.collectAsStateWithLifecycle()
                    val missionsRefreshing by session.missions.refreshing.collectAsStateWithLifecycle()
                    val missionWaits by session.missions.waits.collectAsStateWithLifecycle()
                    val creatingMission by session.newMission.state.collectAsStateWithLifecycle()
                    val folderChecks by session.folders.known.collectAsStateWithLifecycle()
                    val showSheet = { sheet: HomeSheet ->
                        if (sheets.show(sheet) == HomeSheet.NewMission && creatingMission !is NewMissionState.Starting) session.newMission.acknowledge()
                    }
                    val openConnectionSettings = { machineId: MachineId ->
                        openConnectionSettings(machineId, machines, showSheet) { router.requestPush(Screen.Settings) }
                    }
                    val loadedSessions = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
                    val suggested = { ui: MachineUi -> (recentCwds(loadedSessions, ui.machine.id) + ui.machine.repoDirs).distinct() }
                    val folders = { ui: MachineUi -> suggested(ui).filter { folderChecks[FolderKey(ui.machine.id, it)] != false } }
                    val checkFolders = { ui: MachineUi -> session.folders.check(ui.machine.id, suggested(ui)) }
                    LaunchedEffect(creatingMission) {
                        (creatingMission as? NewMissionState.Created)?.let {
                            session.newMission.acknowledge()
                            val created = OpenSession(it.machineId, it.sessionId, "")
                            val landing = missionLanding(sheets.open == HomeSheet.NewMission, missionFrom, router.session)
                            missionsEntry++
                            when (landing) {
                                MissionLanding.ListOnly -> session.missions.refresh()
                                MissionLanding.OpenAndCloseOrigin -> router.requestLandMission(created, closeOrigin = router.top)
                                MissionLanding.Open -> router.requestLandMission(created)
                            }
                            if (landing != MissionLanding.ListOnly) {
                                sheets.close(HomeSheet.NewMission)
                                missionFrom = null
                            }
                        }
                    }
                    val machineSheet = openMachine?.let { id -> machines.firstOrNull { it.machine.id == id } }
                    val sheetOpen = sheets.isShown { id -> machineSheet?.machine?.id == id }
                    LaunchedEffect(startedSession) {
                        startedSession?.let {
                            session.chats.acknowledge(it)
                            val made = OpenSession(it.machineId, it.sessionId, "")
                            router.requestLandNewSession(made, onListed = session.sessions::refresh)
                        }
                    }
                    val archiveEvents by session.chats.archiveEvents.collectAsStateWithLifecycle()
                    LaunchedEffect(archiveEvents, router, session.chats.archiveStreamEpoch) {
                        router.reconcileArchiveEvents(session.chats.archiveStreamEpoch, archiveEvents)
                    }
                    val actionErrors by session.chats.actionErrors.collectAsStateWithLifecycle()
                    LaunchedEffect(actionErrors) {
                        for (error in actionErrors) {
                            if (!session.chats.acknowledgeActionError(error.id)) continue
                            val message = when (error) {
                                is SessionActionError.Offline -> getString(R.string.session_action_offline)
                                is SessionActionError.UnsavedEdits -> getString(R.string.session_archive_unsaved_edits)
                                is SessionActionError.Failed -> error.message
                            }
                            Toast.makeText(this@MainActivity, message, Toast.LENGTH_LONG).show()
                        }
                    }
                    val account = Account(accountName(signedIn.credential))
                    val connection = connectionOf(machines, loaded)
                    ReportOnScreen(session.unread, router.session?.let { SessionKey(it.machineId, it.sessionId) })
                    val online = machines.filter { it.status == MachineStatus.Online }
                    AdaptiveNav(
                        router = router,
                        sidebarState = sidebar,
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
                                selected = { row -> router.session?.let { it.machineId == row.machineId && it.sessionId == row.id } == true },
                                refreshing = refreshing,
                                onRefresh = {
                                    session.machines.refresh()
                                    session.sessions.refresh()
                                    session.workstreams.refresh()
                                    session.automations.refresh()
                                },
                                workstreams = sidebarWorkstreams(session.workstreams),
                                onWorkstream = { fromHome(Screen.Workstream(it.id, it.title?.value.orEmpty(), machineOf(it.orchestrator, machines)?.machine?.id)) },
                                selectedWorkstream = (router.top as? Screen.Workstream)?.id,
                                onAutomations = { fromHome(Screen.Automations) },
                                selectedAutomations = router.top == Screen.Automations,
                                onSessionLongPress = { showSheet(HomeSheet.SessionActions(OpenSession(it.machineId, it.id, it.title))) },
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
                                    onStart = { machineId, cwd, settings, message, retiring ->
                                        session.chats.create(machineId.value, cwd, settings, message, retiring)
                                    },
                                    onCheckFolders = checkFolders,
                                    legacyOverrides = { machineId -> legacyOverrides[machineId] },
                                    onKeepLegacy = session.chats::keepLegacy,
                                    notices = startNotices(creatingMission, sheets.open),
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
                                        val controller = session.chats.open(current.machineId.value, current.sessionId, myTaskId)
                                        ChatScreen(
                                            controller = controller,
                                            fallbackTitle = liveTitle ?: current.title.ifEmpty { null },
                                            onBack = { router.requestClose(screen) },
                                            onStartMission = {
                                                if (creatingMission is NewMissionState.Failed) session.newMission.acknowledge()
                                                missionFrom = MissionOrigin(current.machineId, current.sessionId, controller.state.value.cwd)
                                                showSheet(HomeSheet.NewMission)
                                            },
                                            onOpenSession = { forked -> router.requestShowSession(current.onSameMachine(forked)) },
                                            machineName = machines.firstOrNull { it.machine.id == current.machineId }?.machine?.name,
                                            onArchived = { router.requestRemoveSession(SessionKey(current.machineId, current.sessionId)) },
                                            onSpecHandoff = { handoff -> router.requestShowSession(current.onSameMachine(handoff.sessionId)) },
                                            onRewound = { rewound ->
                                                session.chats.rewound(current.machineId.value, current.sessionId, rewound, myTaskId)
                                                router.requestShowSession(current.onSameMachine(rewound.sessionId))
                                                session.sessions.refresh()
                                            },
                                            rewindGate = rewindGate(sessions, SessionKey(current.machineId, current.sessionId)),
                                            onReconnect = { session.machines.reconnect(current.machineId) },
                                            onOpenSettings = { openConnectionSettings(current.machineId) },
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
                                            controller = session.chats.open(mission.machineId.value, mission.sessionId, myTaskId),
                                            listed = listed,
                                            fallbackTitle = mission.title.ifEmpty { null },
                                            waitOf = { worker -> missionWaits[SessionKey(mission.machineId, worker)] },
                                            onBack = { router.requestClose(screen) },
                                            onOpenWorker = { router.requestPush(Screen.Session(OpenSession(mission.machineId, it.sessionId, it.name))) },
                                            controls = remember { session.missions.controls(SessionKey(mission.machineId, mission.sessionId)) },
                                            onOpenSession = { router.requestPush(Screen.Session(mission.onSameMachine(it))) },
                                            onReconnect = { session.machines.reconnect(mission.machineId) },
                                            onOpenSettings = { openConnectionSettings(mission.machineId) },
                                            onArchived = { router.requestRemoveSession(SessionKey(mission.machineId, mission.sessionId)) },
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
                                        onMission = { router.requestPush(Screen.Mission(OpenSession(it.machineId, it.sessionId, it.title))) },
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
                                        onBack = { router.requestClose(screen) },
                                        onOpen = { machineId, sessionId, title -> router.requestPush(Screen.Session(OpenSession(machineId, sessionId, title))) },
                                        onNavigateTarget = { target ->
                                            when (target) {
                                                SearchTarget.NewSession -> fromHome(null)
                                                SearchTarget.Automations -> fromHome(Screen.Automations)
                                                SearchTarget.Missions -> {
                                                    missionsEntry++
                                                    fromHome(Screen.Missions)
                                                }
                                                SearchTarget.Inbox -> fromHome(Screen.Inbox)
                                                SearchTarget.Settings -> fromHome(Screen.Settings)
                                                SearchTarget.SettingsGeneral -> router.requestPush(Screen.SettingsGeneral)
                                                SearchTarget.SettingsAppearance -> router.requestPush(Screen.SettingsAppearance)
                                                SearchTarget.SettingsNotifications -> showNotificationSettings()
                                            }
                                        },
                                        onSessionLongPress = { machineId, sessionId, title ->
                                            showSheet(HomeSheet.SessionActions(OpenSession(machineId, sessionId, title)))
                                        },
                                    )
                                }
                                Screen.Automations -> saved.SaveableStateProvider("automations") {
                                    val automations = session.automations.collectShown()
                                    val automationsRefreshing by session.automations.refreshing.collectAsStateWithLifecycle(session.automations.isRefreshing)
                                    AutomationsScreen(
                                        state = automations,
                                        refreshing = automationsRefreshing,
                                        onRefresh = session.automations::refresh,
                                        onOpenWeb = { openInCustomTab(it) },
                                    )
                                }
                                Screen.Inbox -> saved.SaveableStateProvider("inbox") {
                                    InboxScreen(
                                        pending = pending,
                                        titleOf = { request -> loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title },
                                        machineNameOf = { id -> machines.firstOrNull { it.machine.id == id }?.machine?.name },
                                        online = { id -> id in ready },
                                        onOpen = { request ->
                                            val title = loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title
                                            router.requestPush(Screen.Session(OpenSession(request.machineId, request.sessionId, title.orEmpty())))
                                        },
                                        onAnswerPermission = { request, answer -> session.approvals.answer(request.key, answer) },
                                        onAnswerQuestion = { request, answer -> session.approvals.answer(request.key, answer) },
                                    )
                                }
                                is Screen.Workstream -> saved.SaveableStateProvider("workstream ${screen.id}") {
                                    val workstreams = session.workstreams.collectShown()
                                    val found = (workstreams as? CloudState.Loaded)?.value?.firstOrNull { it.id == screen.id }?.let { machineOf(it.orchestrator, machines)?.machine?.id }
                                    if (screen.machineId == null && found != null) LaunchedEffect(found) { router.learned(screen.copy(machineId = found)) }
                                    WorkstreamScreen(
                                        state = workstreams,
                                        id = screen.id,
                                        fallbackTitle = screen.title,
                                        reachOf = { reachOf(it, machines) },
                                        chatMachine = screen.machineId,
                                        onBack = { router.requestClose(screen) },
                                        onOpen = { router.requestPush(Screen.Session(it)) },
                                        orchestratorChat = { machineId ->
                                            LifecycleStartEffect(machineId) {
                                                val stop = session.machines.keepAwake(machineId)
                                                onStopOrDispose { stop() }
                                            }
                                            ChatScreen(
                                                session.chats.open(machineId.value, screen.id, myTaskId),
                                                screen.title.ifEmpty { null },
                                                onBack = { router.requestClose(screen) },
                                                embedded = true,
                                                onOpenSession = { forked -> router.requestPush(Screen.Session(OpenSession(machineId, forked.sessionId, forked.title))) },
                                                onReconnect = { session.machines.reconnect(machineId) },
                                                onOpenSettings = { openConnectionSettings(machineId) },
                                            )
                                        },
                                        onRetry = session.workstreams::refresh,
                                    )
                                }
                                Screen.Settings -> saved.SaveableStateProvider("settings") {
                                    SettingsScreen(
                                        account = account,
                                        connection = connection,
                                        settings = appSettings,
                                        dark = dark,
                                        onGeneral = { router.requestPush(Screen.SettingsGeneral) },
                                        onAppearance = { router.requestPush(Screen.SettingsAppearance) },
                                        onNotifications = ::showNotificationSettings,
                                        onOpenWeb = { openInCustomTab(it) },
                                        onDisableDynamicLoadingStatuses = app.settings::setDisableDynamicLoadingStatuses,
                                        exportRows = { ExportRows(exportState, exportOpenUnhandled, shown = !LocalSurfaceFocus.current.covered, onExport, onShareExport, onOpenExport, onDismissExport) },
                                        onBack = { router.requestClose(screen) },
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
                                        onBack = { router.requestClose(screen) },
                                        onLogOut = { router.requestLogOut(sidebar) },
                                    )
                                }
                                Screen.SettingsAppearance -> AppearanceScreen(
                                    settings = appSettings,
                                    dark = dark,
                                    onPickPreset = { app.settings.pickPreset(it, dark) },
                                    onBack = { router.requestClose(screen) },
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
                                    router.requestLogOut(sidebar)
                                },
                                updatedAt = sessionsUpdatedAt,
                            )
                            MachineSheet(
                                machine = machineSheet,
                                prefs = openMachine?.let(session.machines::prefsFor) ?: MachinePrefs(),
                                endpoint = openMachine?.let(session.machines::endpointOf),
                                onSave = { prefs -> openMachine?.let { session.machines.savePrefs(it, prefs) } },
                                onDismiss = { openMachine?.let { sheets.close(HomeSheet.Machine(it)) } },
                            )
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
                            val sessionActionTarget = sheets.sessionActions
                            SessionRowActionSheet(
                                session = sessionActionTarget,
                                online = sessionActionTarget?.machineId?.let { it in ready } == true,
                                onRename = { machineId, sessionId, newTitle ->
                                    session.chats.renameSession(SessionKey(machineId, sessionId), newTitle)
                                },
                                onArchive = { machineId, sessionId ->
                                    requestSessionRowArchive(
                                        key = SessionKey(machineId, sessionId),
                                        activeSession = router.session,
                                        chats = session.chats,
                                        taskId = myTaskId,
                                        sidebar = sidebar,
                                    )
                                },
                                onDismiss = { sessionActionTarget?.let { sheets.close(HomeSheet.SessionActions(it)) } },
                            )
                        },
                    )
                    }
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
        sessionFromIntent(intent)?.let { requestedSession.value = it }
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

internal fun ComponentActivity.applySystemBars(dark: Boolean) {
    val barStyle = if (dark) {
        SystemBarStyle.dark(Color.TRANSPARENT)
    } else {
        SystemBarStyle.light(Color.TRANSPARENT, Color.TRANSPARENT)
    }
    enableEdgeToEdge(statusBarStyle = barStyle, navigationBarStyle = barStyle)
    // Android adds a contrast scrim behind 3-button navigation and enableEdgeToEdge resets this flag on Q+,
    // so clearing it must run after every enableEdgeToEdge call.
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        window.isNavigationBarContrastEnforced = false
    }
}

@Composable
internal fun SyncSystemBars(activity: ComponentActivity) {
    val isDark = FactoryTheme.colors.isDark
    DisposableEffect(activity, isDark) {
        activity.applySystemBars(isDark)
        onDispose {}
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

internal data class MissionOrigin(val machineId: MachineId, val sessionId: String, val cwd: String?) {
    companion object {
        val Saver = Saver<MissionOrigin?, ArrayList<String?>>(
            save = { it?.let { origin -> arrayListOf(origin.machineId.value, origin.sessionId, origin.cwd) } },
            restore = { saved ->
                val machineId = saved.getOrNull(0)?.takeIf(String::isNotEmpty) ?: return@Saver null
                val sessionId = saved.getOrNull(1) ?: return@Saver null
                MissionOrigin(MachineId(machineId), sessionId, saved.getOrNull(2))
            },
        )
    }
}

internal fun sessionFromIntent(intent: Intent?): OpenSession? {
    val machineId = intent?.getStringExtra(Notifier.EXTRA_MACHINE)?.takeIf { it.isNotBlank() }?.let(::MachineId) ?: return null
    val sessionId = intent.getStringExtra(Notifier.EXTRA_SESSION)?.takeIf { it.isNotBlank() } ?: return null
    return OpenSession(machineId, sessionId, "")
}

internal data class OpenSession(val machineId: MachineId, val sessionId: String, val title: String)

internal fun OpenSession.onSameMachine(sessionId: String) = OpenSession(machineId, sessionId, "")

internal fun OpenSession.onSameMachine(forked: Forked) = OpenSession(machineId, forked.sessionId, forked.title)


/** A New Mission start that ended while its sheet was closed, shown on the New session screen until the sheet opens again. */
sealed interface StartNotice {
    data class MissionFailed(val message: String) : StartNotice

    data object MissionNotReady : StartNotice
}

internal fun startNotices(mission: NewMissionState, open: HomeSheet?): List<StartNotice> = listOfNotNull(
    when (mission) {
        is NewMissionState.Failed -> StartNotice.MissionFailed(mission.message)
        is NewMissionState.NotReady -> StartNotice.MissionNotReady
        else -> null
    }?.takeIf { open != HomeSheet.NewMission },
)

internal enum class MissionLanding { ListOnly, Open, OpenAndCloseOrigin }

internal fun missionLanding(sheetOpen: Boolean, origin: MissionOrigin?, onScreen: OpenSession?): MissionLanding = when {
    !sheetOpen -> MissionLanding.ListOnly
    origin != null && onScreen != null && onScreen.machineId == origin.machineId && onScreen.sessionId == origin.sessionId -> MissionLanding.OpenAndCloseOrigin
    else -> MissionLanding.Open
}

internal fun requestSessionRowArchive(
    key: SessionKey,
    activeSession: OpenSession?,
    chats: ChatSessions,
    taskId: Int,
    sidebar: SidebarState? = null,
): Boolean {
    val isOnScreen = activeSession != null &&
        activeSession.machineId == key.machineId &&
        activeSession.sessionId == key.sessionId
    if (isOnScreen && !chats.hasUnsavedFileEdits(key, excludingTaskId = taskId)) {
        if (!chats.requestArchiveLeave(key, taskId)) {
            sidebar?.closeDrawer()
            return false
        }
    }
    return chats.archiveSession(key, initiatingTaskId = taskId)
}

internal fun openConnectionSettings(
    machineId: MachineId,
    machines: List<MachineUi>,
    onShowMachine: (HomeSheet.Machine) -> Unit,
    onFallbackSettings: () -> Unit,
) {
    if (machines.any { it.machine.id == machineId }) {
        onShowMachine(HomeSheet.Machine(machineId))
    } else {
        onFallbackSettings()
    }
}

@Composable
private fun accountName(credential: Credential): String = when (credential) {
    is Credential.ApiKey -> stringResource(R.string.account_api_key)
    is Credential.WorkOs -> WorkOsAuth.jwtClaim(credential.accessToken, "email") ?: stringResource(R.string.account_factory)
}
