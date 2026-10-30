package dev.parthd.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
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
import androidx.core.content.ContextCompat
import androidx.core.content.edit
import androidx.core.net.toUri
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.AuthState
import dev.parthd.android.chat.ChatController
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.ChatSessions
import dev.parthd.android.chat.NewSessionSheet
import dev.parthd.android.chat.NewSessionState
import dev.parthd.android.chat.SessionExit
import dev.parthd.android.chat.rewindOffered
import dev.parthd.android.debug.export.ExportIntents
import dev.parthd.android.home.AllSessionsScreen
import dev.parthd.android.home.HomeScreen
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
import dev.parthd.android.settings.SettingsScreen
import dev.parthd.android.signin.SignInScreen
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

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        // A recreated Activity already shows what its first intent asked for.
        if (savedInstanceState == null) requestedSession.value = sessionFrom(intent)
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
                if (authState is AuthState.SignedIn) {
                    val machines by app.machines.machines.collectAsStateWithLifecycle()
                    val loaded by app.machines.loaded.collectAsStateWithLifecycle()
                    val notice by app.machines.notice.collectAsStateWithLifecycle()
                    var openMachine by rememberSaveable { mutableStateOf<String?>(null) }
                    val exportState by exporter.state.collectAsStateWithLifecycle()
                    var exportOpenUnhandled by rememberSaveable { mutableStateOf(false) }
                    val sessions by app.unread.state.collectAsStateWithLifecycle()
                    var openSession by rememberSaveable(stateSaver = OpenSession.Saver) { mutableStateOf<OpenSession?>(null) }
                    val current = openSession
                    val requested by requestedSession.collectAsStateWithLifecycle()
                    LaunchedEffect(requested) {
                        val target = requested ?: return@LaunchedEffect
                        requestedSession.value = null
                        app.chats.openInPlace(current, target) { openSession = it }
                    }
                    LaunchedEffect(Unit) { askForNotifications() }
                    // Keeps Home's scroll position and expanded projects while a session is open.
                    val saved = rememberSaveableStateHolder()
                    var newSession by rememberSaveable { mutableStateOf(false) }
                    val creating by app.chats.creating.collectAsStateWithLifecycle()
                    val newSessionDefaults by app.chats.defaults.collectAsStateWithLifecycle()
                    val legacyOverrides by app.chats.legacy.byMachine.collectAsStateWithLifecycle()
                    val sessionsUpdatedAt by app.sessions.updatedAt.collectAsStateWithLifecycle()
                    val refreshing by app.sessions.refreshing.collectAsStateWithLifecycle()
                    var missionsOpen by rememberSaveable { mutableStateOf(false) }
                    // Bumped on each opening of Mission Control, so it starts at the newest mission.
                    var missionsEntry by rememberSaveable { mutableIntStateOf(0) }
                    // Kept under an open session, so Back from a session opened here returns to the inbox.
                    var inboxOpen by rememberSaveable { mutableStateOf(false) }
                    val pending by app.approvals.pending.collectAsStateWithLifecycle()
                    val ready by app.machines.readyConnections.collectAsStateWithLifecycle()
                    // Kept under an open session, so Back from a session opened here returns to the list.
                    var allSessionsOpen by rememberSaveable { mutableStateOf(false) }
                    var settingsOpen by rememberSaveable { mutableStateOf(false) }
                    val search by app.search.state.collectAsStateWithLifecycle()
                    // A worker opened from a mission sits on top of it in openSession, so Back returns to the mission.
                    var openMission by rememberSaveable(stateSaver = OpenSession.Saver) { mutableStateOf<OpenSession?>(null) }
                    var newMission by rememberSaveable { mutableStateOf(false) }
                    // Set when "Start a mission" opened the sheet over a session, to pre-fill its machine and folder.
                    var missionFrom by rememberSaveable(stateSaver = MissionOrigin.Saver) { mutableStateOf<MissionOrigin?>(null) }
                    val missions by app.missions.state.collectAsStateWithLifecycle()
                    val missionWaits by app.missions.waits.collectAsStateWithLifecycle()
                    val creatingMission by app.newMission.state.collectAsStateWithLifecycle()
                    val folderChecks by app.folders.known.collectAsStateWithLifecycle()
                    val loadedSessions = (sessions as? SessionsState.Loaded)?.groups?.flatMap { it.sessions }.orEmpty()
                    val suggested = { ui: MachineUi -> (recentCwds(loadedSessions, ui.machine.id) + ui.machine.repoDirs).distinct() }
                    // A folder not checked yet stays suggested; only one its machine reports missing goes.
                    val folders = { ui: MachineUi -> suggested(ui).filter { folderChecks[ui.machine.id to it] != false } }
                    val checkFolders = { ui: MachineUi -> app.folders.check(ui.machine.id, suggested(ui)) }
                    val landMission = { landing: MissionLanding, created: OpenSession ->
                        val nav = MissionsNav(missionsOpen, missionsEntry, openMission).landed(landing, created)
                        missionsOpen = nav.open
                        missionsEntry = nav.entry
                        openMission = nav.mission
                    }
                    LaunchedEffect(creatingMission) {
                        (creatingMission as? NewMissionState.Created)?.let {
                            app.newMission.acknowledge()
                            val session = openSession
                            val landing = missionLanding(newMission, missionFrom, session)
                            val created = OpenSession(it.machineId, it.sessionId, "")
                            if (landing != MissionLanding.ListOnly) {
                                newMission = false
                                missionFrom = null
                            }
                            when (landing) {
                                MissionLanding.ListOnly -> {
                                    app.missions.refresh()
                                    landMission(landing, created)
                                }
                                // The origin's ChatScreen lands the mission through onLeave once its unsaved-edit prompt lets it go.
                                MissionLanding.OpenAndCloseOrigin -> session?.let { s ->
                                    if (app.chats.mayLeave(s, SessionExit.Open(created.machineId, created.sessionId, mission = true))) {
                                        app.chats.close(s.machineId, s.sessionId)
                                        openSession = null
                                        landMission(landing, created)
                                    }
                                }
                                MissionLanding.Open -> landMission(landing, created)
                            }
                        }
                    }
                    // The export banner would otherwise sit under the sheet's scrim, still readable.
                    val sheetOpen = openMachine != null || newSession || newMission
                    // Keyed on the export too, so one that finishes while a sheet is open is hidden as well.
                    LaunchedEffect(sheetOpen, exportState) { if (sheetOpen) exporter.dismiss() }
                    LaunchedEffect(creating) {
                        (creating as? NewSessionState.Created)?.let {
                            app.chats.acknowledge()
                            val sheetOpen = newSession
                            newSession = false
                            app.chats.landNewSession(sheetOpen, openSession, OpenSession(it.machineId, it.sessionId, ""), list = app.sessions::refresh) { openSession = it }
                        }
                    }
                    val newMissionSheet: @Composable (String?, String?) -> Unit = { machineId, folder ->
                        NewMissionSheet(
                            visible = newMission,
                            machines = machines.filter { it.status == MachineStatus.Online },
                            folders = folders,
                            state = creatingMission,
                            onStart = app.newMission::start,
                            onProceed = app.newMission::proceed,
                            onBackToForm = app.newMission::acknowledge,
                            onDismiss = {
                                if (creatingMission !is NewMissionState.Starting) app.newMission.acknowledge()
                                newMission = false
                            },
                            initialMachineId = machineId,
                            initialFolder = folder,
                            onCheckFolders = checkFolders,
                        )
                    }
                    val mission = openMission
                    // A worker opened from a mission sits on top of it, so it is the one on screen.
                    val onScreen = (current ?: mission)?.let { SessionKey(it.machineId, it.sessionId) }
                    ReportOnScreen(app.unread, onScreen)
                    if (current != null) {
                        val listed = (sessions as? SessionsState.Loaded)?.groups
                            ?.firstNotNullOfOrNull { group -> group.sessions.firstOrNull { it.machineId == current.machineId && it.id == current.sessionId } }
                        val liveTitle = listed?.title
                        val subagent = (sessions as? SessionsState.Loaded)?.subagents.orEmpty().contains(SessionKey(current.machineId, current.sessionId))
                        LifecycleStartEffect(current.machineId) {
                            val stop = app.machines.keepAwake(current.machineId)
                            onStopOrDispose { stop() }
                        }
                        SessionRoute(app.chats, current, onClosed = { openSession = null }) { controller, close ->
                            Box {
                                ChatScreen(
                                    controller = controller,
                                    fallbackTitle = liveTitle ?: current.title.ifEmpty { null },
                                    onBack = close,
                                    onStartMission = {
                                        if (creatingMission is NewMissionState.Failed) app.newMission.acknowledge()
                                        missionFrom = MissionOrigin(current.machineId, current.sessionId, controller.state.value.cwd)
                                        newMission = true
                                    },
                                    onOpenSession = { forked ->
                                        close()
                                        openSession = current.onSameMachine(forked)
                                    },
                                    machineName = machines.firstOrNull { it.machine.id == current.machineId }?.machine?.name,
                                    onArchived = {
                                        close()
                                        app.sessions.refresh()
                                    },
                                    onSpecHandoff = { handoff ->
                                        app.chats.close(current.machineId, current.sessionId)
                                        openSession = OpenSession(current.machineId, handoff.sessionId, "")
                                    },
                                    onLeave = { exit ->
                                        close()
                                        val target = OpenSession(exit.machineId, exit.sessionId, "")
                                        if (exit.mission) landMission(MissionLanding.OpenAndCloseOrigin, target) else openSession = target
                                    },
                                    // Desktop hides rewind on mission and subagent sessions, so a worker gets none whether opened from its mission or the list.
                                    onRewound = if (rewindOffered(fromMission = mission != null, listed, subagent)) {
                                        { rewound ->
                                            app.chats.rewound(current.machineId, current.sessionId, rewound)
                                            openSession = current.onSameMachine(rewound.sessionId)
                                            app.sessions.refresh()
                                        }
                                    } else {
                                        null
                                    },
                                )
                                val from = missionFrom
                                if (from != null && from.sessionId == current.sessionId) {
                                    newMissionSheet(from.machineId, from.cwd)
                                }
                            }
                        }
                    } else if (mission != null) {
                        val close = {
                            app.chats.close(mission.machineId, mission.sessionId)
                            openMission = null
                        }
                        BackHandler(onBack = close)
                        val listed = (missions as? MissionsState.Loaded)?.missions?.firstOrNull { it.machineId == mission.machineId && it.sessionId == mission.sessionId }
                        LifecycleStartEffect(mission) {
                            val hide = app.missions.show()
                            val stop = app.machines.keepAwake(mission.machineId)
                            onStopOrDispose {
                                hide()
                                stop()
                            }
                        }
                        key(mission.machineId, mission.sessionId) {
                            MissionScreen(
                                controller = app.chats.open(mission.machineId, mission.sessionId),
                                listed = listed,
                                fallbackTitle = mission.title.ifEmpty { null },
                                waitOf = { worker -> missionWaits[mission.machineId to worker] },
                                onBack = close,
                                onOpenWorker = { openSession = OpenSession(mission.machineId, it.sessionId, it.name) },
                                controls = remember { app.missions.controls(mission.machineId, mission.sessionId) },
                                onOpenSession = { openSession = OpenSession(mission.machineId, it, "") },
                            )
                        }
                    } else if (missionsOpen) saved.SaveableStateProvider("missions") {
                        BackHandler { missionsOpen = false }
                        LifecycleStartEffect(Unit) {
                            val hide = app.missions.show()
                            onStopOrDispose { hide() }
                        }
                        val online = machines.filter { it.status == MachineStatus.Online }
                        Box {
                            MissionsScreen(
                                state = missions,
                                onBack = { missionsOpen = false },
                                onMission = { openMission = OpenSession(it.machineId, it.sessionId, it.title) },
                                onNewMission = {
                                    if (creatingMission is NewMissionState.Failed) app.newMission.acknowledge()
                                    newMission = true
                                },
                                canStart = online.isNotEmpty(),
                                onRefresh = app.missions::refresh,
                                entry = missionsEntry,
                            )
                            newMissionSheet(null, null)
                        }
                    } else if (allSessionsOpen) saved.SaveableStateProvider("all sessions") {
                        val leave = {
                            app.search.clear()
                            allSessionsOpen = false
                        }
                        BackHandler(onBack = leave)
                        AllSessionsScreen(
                            sessions = sessions,
                            machines = machines,
                            search = search,
                            onSearch = app.search::search,
                            onRetry = app.search::retry,
                            onBack = leave,
                            onOpen = { machineId, sessionId, title -> openSession = OpenSession(machineId, sessionId, title) },
                        )
                    } else if (inboxOpen) saved.SaveableStateProvider("inbox") {
                        BackHandler { inboxOpen = false }
                        InboxScreen(
                            pending = pending,
                            titleOf = { request -> loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title },
                            machineNameOf = { id -> machines.firstOrNull { it.machine.id == id }?.machine?.name },
                            online = { id -> id in ready },
                            onBack = { inboxOpen = false },
                            onOpen = { request ->
                                val title = loadedSessions.firstOrNull { it.machineId == request.machineId && it.id == request.sessionId }?.title
                                openSession = OpenSession(request.machineId, request.sessionId, title.orEmpty())
                            },
                            onAnswerPermission = { request, answer -> app.approvals.answer(request.machineId, request.requestId, answer) },
                            onAnswerQuestion = { request, answer -> app.approvals.answer(request.machineId, request.requestId, answer) },
                        )
                    } else if (settingsOpen) saved.SaveableStateProvider("settings") {
                        BackHandler { settingsOpen = false }
                        SettingsScreen(
                            settings = appSettings,
                            dark = dark,
                            onPickPreset = { app.settings.pickPreset(it, dark) },
                            onDisableDynamicLoadingStatuses = app.settings::setDisableDynamicLoadingStatuses,
                            onBack = { settingsOpen = false },
                        )
                    } else saved.SaveableStateProvider("home") {
                        Box {
                            HomeScreen(
                                machines = machines,
                                loaded = loaded,
                                notice = notice,
                                onMachine = { openMachine = it },
                                onWake = app.machines::wake,
                                onRetry = {
                                    app.machines.dismissNotice()
                                    app.machines.refresh()
                                },
                                exportState = exportState,
                                exportOpenUnhandled = exportOpenUnhandled,
                                onExport = {
                                    exportOpenUnhandled = false
                                    if (needsStoragePermission()) {
                                        storagePermission.launch(Manifest.permission.WRITE_EXTERNAL_STORAGE)
                                    } else {
                                        app.exportLogs()
                                    }
                                },
                                onShareExport = { done ->
                                    try {
                                        startActivity(ExportIntents.shareIntent(done.contentUri))
                                    } catch (e: ActivityNotFoundException) {
                                        exportOpenUnhandled = true
                                    }
                                },
                                onOpenExport = { done ->
                                    try {
                                        startActivity(ExportIntents.openIntent(done.contentUri))
                                    } catch (e: ActivityNotFoundException) {
                                        exportOpenUnhandled = true
                                    }
                                },
                                onDismissExport = {
                                    exportOpenUnhandled = false
                                    exporter.dismiss()
                                },
                                onShareDiagnostics = { shareDiagnostics(ExportIntents.diagnosticsIssueUrl(app.facts)) },
                                onLogOut = app.auth::signOut,
                                sessions = sessions,
                                onSession = { openSession = OpenSession(it.machineId, it.id, it.title) },
                                onNewSession = {
                                    if (creating is NewSessionState.Failed) app.chats.acknowledge()
                                    newSession = true
                                },
                                sessionsUpdatedAt = sessionsUpdatedAt,
                                refreshing = refreshing,
                                onRefresh = {
                                    app.machines.refresh()
                                    app.sessions.refresh()
                                },
                                onMissions = {
                                    missionsEntry++
                                    missionsOpen = true
                                },
                                inboxCount = pending.size,
                                onInbox = { inboxOpen = true },
                                onAllSessions = { allSessionsOpen = true },
                                onSettings = { settingsOpen = true },
                            )
                            val selected = machines.firstOrNull { it.machine.id == openMachine }
                            MachineSheet(
                                machine = selected,
                                prefs = openMachine?.let(app.machines::prefsFor) ?: MachinePrefs(),
                                endpoint = openMachine?.let(app.machines::endpointOf),
                                onSave = { prefs -> openMachine?.let { app.machines.savePrefs(it, prefs) } },
                                onDismiss = { openMachine = null },
                            )
                            NewSessionSheet(
                                visible = newSession,
                                machines = machines.filter { it.status == MachineStatus.Online },
                                folders = folders,
                                defaults = { machineId -> newSessionDefaults[machineId] },
                                onLoadDefaults = app.chats::loadDefaults,
                                state = creating,
                                onStart = app.chats::create,
                                onDismiss = { newSession = false },
                                onCheckFolders = checkFolders,
                                legacyOverrides = { machineId -> legacyOverrides[machineId] },
                                onKeepLegacy = app.chats::keepLegacy,
                            )
                        }
                    }
                } else {
                    SignInScreen(
                        state = authState,
                        onSignInWithFactory = app.auth::signInWithFactory,
                        onSubmitApiKey = app.auth::signInWithApiKey,
                        onOpenBrowser = ::openInCustomTab,
                        onCancel = app.auth::cancel,
                    )
                }
            }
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

    /** Once per install, the first time a signed-in Home shows. Android shows the prompt at most twice anyway. */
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

/** Whether [session] may give way to [exit] now. If not, its unsaved-edit prompt holds [exit] and the screen takes it later. */
internal fun ChatSessions.mayLeave(session: OpenSession, exit: SessionExit): Boolean = open(session.machineId, session.sessionId).files.requestLeave(exit)

/** Opens [target] in place of [current], once [current] may go. */
internal fun ChatSessions.openInPlace(current: OpenSession?, target: OpenSession, show: (OpenSession) -> Unit) {
    if (current?.machineId == target.machineId && current.sessionId == target.sessionId) return
    if (current != null) {
        if (!mayLeave(current, SessionExit.Open(target.machineId, target.sessionId))) return
        close(current.machineId, current.sessionId)
    }
    show(target)
}

/** A session New session made opens in place of [current], once [current] may go. One whose sheet was dismissed while it started is only listed. */
internal fun ChatSessions.landNewSession(sheetOpen: Boolean, current: OpenSession?, created: OpenSession, list: () -> Unit, show: (OpenSession) -> Unit) {
    if (sheetOpen) openInPlace(current, created, show) else list()
}

/** The open [session]'s screen. Back and [screen]'s `close` drop its controller, then call [onClosed]. */
@Composable
internal fun SessionRoute(
    chats: ChatSessions,
    session: OpenSession,
    onClosed: () -> Unit,
    screen: @Composable (controller: ChatController, close: () -> Unit) -> Unit,
) {
    val close = {
        chats.close(session.machineId, session.sessionId)
        onClosed()
    }
    BackHandler(onBack = close)
    key(session.machineId, session.sessionId) { screen(chats.open(session.machineId, session.sessionId), close) }
}

internal enum class MissionLanding { ListOnly, Open, OpenAndCloseOrigin }

/** Where a created mission leads. One whose sheet was dismissed while it started is only listed. */
internal fun missionLanding(sheetOpen: Boolean, origin: MissionOrigin?, onScreen: OpenSession?): MissionLanding = when {
    !sheetOpen -> MissionLanding.ListOnly
    origin != null && onScreen != null && onScreen.machineId == origin.machineId && onScreen.sessionId == origin.sessionId -> MissionLanding.OpenAndCloseOrigin
    else -> MissionLanding.Open
}

/** Mission Control's place on screen: whether it is open, its entry count, and the mission open over it. */
internal data class MissionsNav(val open: Boolean, val entry: Int, val mission: OpenSession?)

/** Mission Control once [created] lands. Each landing is a new entry, so the list starts at the newest mission, this one. */
internal fun MissionsNav.landed(landing: MissionLanding, created: OpenSession): MissionsNav = when (landing) {
    MissionLanding.ListOnly -> copy(entry = entry + 1)
    MissionLanding.Open, MissionLanding.OpenAndCloseOrigin -> MissionsNav(open = true, entry = entry + 1, mission = created)
}
