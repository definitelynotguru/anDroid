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
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.Composable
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
import dev.parthd.android.chat.ChatScreen
import dev.parthd.android.chat.NewSessionSheet
import dev.parthd.android.chat.NewSessionState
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
import dev.parthd.android.sessions.SessionsState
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
                    val sessions by app.sessions.state.collectAsStateWithLifecycle()
                    var stack by rememberSaveable(stateSaver = NavStack.Saver) { mutableStateOf(NavStack()) }
                    // Every move goes through here, so a screen that leaves the stack also ends its chat or search.
                    val navigate = { next: NavStack ->
                        for (gone in stack.closedBy(next)) when (gone) {
                            is Screen.Session -> app.chats.close(gone.open.machineId, gone.open.sessionId)
                            is Screen.Mission -> app.chats.close(gone.open.machineId, gone.open.sessionId)
                            Screen.AllSessions -> app.search.clear()
                            else -> Unit
                        }
                        stack = next
                    }
                    // A callback can land after its screen left the top, and must not close what replaced it.
                    val close = { screen: Screen -> if (stack.top == screen) navigate(stack.pop()) }
                    val requested by requestedSession.collectAsStateWithLifecycle()
                    LaunchedEffect(requested) {
                        val target = requested ?: return@LaunchedEffect
                        requestedSession.value = null
                        navigate(stack.showSession(target))
                    }
                    LaunchedEffect(Unit) { askForNotifications() }
                    // Keeps the scroll and expanded rows of Home and the list screens while a screen covers them.
                    val saved = rememberSaveableStateHolder()
                    var newSession by rememberSaveable { mutableStateOf(false) }
                    val creating by app.chats.creating.collectAsStateWithLifecycle()
                    val newSessionDefaults by app.chats.defaults.collectAsStateWithLifecycle()
                    val legacyOverrides by app.chats.legacy.byMachine.collectAsStateWithLifecycle()
                    val sessionsUpdatedAt by app.sessions.updatedAt.collectAsStateWithLifecycle()
                    val refreshing by app.sessions.refreshing.collectAsStateWithLifecycle()
                    // Bumped on each opening of Mission Control, so it starts at the newest mission.
                    var missionsEntry by rememberSaveable { mutableIntStateOf(0) }
                    val pending by app.approvals.pending.collectAsStateWithLifecycle()
                    val ready by app.machines.readyConnections.collectAsStateWithLifecycle()
                    val search by app.search.state.collectAsStateWithLifecycle()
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
                    LaunchedEffect(creatingMission) {
                        (creatingMission as? NewMissionState.Created)?.let {
                            app.newMission.acknowledge()
                            val created = OpenSession(it.machineId, it.sessionId, "")
                            val landing = missionLanding(newMission, missionFrom, stack.session)
                            missionsEntry++
                            when (landing) {
                                MissionLanding.ListOnly -> app.missions.refresh()
                                MissionLanding.OpenAndCloseOrigin -> navigate(stack.pop().landMission(created))
                                MissionLanding.Open -> navigate(stack.landMission(created))
                            }
                            if (landing != MissionLanding.ListOnly) {
                                newMission = false
                                missionFrom = null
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
                            newSession = false
                            navigate(stack.showSession(OpenSession(it.machineId, it.sessionId, "")))
                        }
                    }
                    val startNewSession = {
                        if (creating is NewSessionState.Failed) app.chats.acknowledge()
                        newSession = true
                    }
                    val online = machines.filter { it.status == MachineStatus.Online }
                    val newMissionSheet: @Composable (String?, String?) -> Unit = { machineId, folder ->
                        NewMissionSheet(
                            visible = newMission,
                            machines = online,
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
                    AdaptiveNav(
                        stack = stack,
                        onBack = { navigate(stack.pop()) },
                        home = {
                            saved.SaveableStateProvider("home") {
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
                                    onSession = { navigate(stack.fromHome(Screen.Session(OpenSession(it.machineId, it.id, it.title)))) },
                                    onNewSession = startNewSession,
                                    sessionsUpdatedAt = sessionsUpdatedAt,
                                    refreshing = refreshing,
                                    onRefresh = {
                                        app.machines.refresh()
                                        app.sessions.refresh()
                                    },
                                    onMissions = {
                                        missionsEntry++
                                        navigate(stack.fromHome(Screen.Missions))
                                    },
                                    inboxCount = pending.size,
                                    onInbox = { navigate(stack.fromHome(Screen.Inbox)) },
                                    onAllSessions = { navigate(stack.fromHome(Screen.AllSessions)) },
                                    onSettings = { navigate(stack.fromHome(Screen.Settings)) },
                                    selected = { row -> stack.session?.let { it.machineId == row.machineId && it.sessionId == row.id } == true },
                                )
                            }
                        },
                        screen = { screen ->
                            when (screen) {
                                is Screen.Session -> {
                                    val current = screen.open
                                    val liveTitle = loadedSessions.firstOrNull { it.machineId == current.machineId && it.id == current.sessionId }?.title
                                    LifecycleStartEffect(current.machineId) {
                                        val stop = app.machines.keepAwake(current.machineId)
                                        onStopOrDispose { stop() }
                                    }
                                    key(current.machineId, current.sessionId) {
                                        val controller = app.chats.open(current.machineId, current.sessionId)
                                        Box {
                                            ChatScreen(
                                                controller = controller,
                                                fallbackTitle = liveTitle ?: current.title.ifEmpty { null },
                                                onBack = { close(screen) },
                                                onStartMission = {
                                                    if (creatingMission is NewMissionState.Failed) app.newMission.acknowledge()
                                                    missionFrom = MissionOrigin(current.machineId, current.sessionId, controller.state.value.cwd)
                                                    newMission = true
                                                },
                                                onOpenSession = { forked -> navigate(stack.showSession(current.onSameMachine(forked))) },
                                                machineName = machines.firstOrNull { it.machine.id == current.machineId }?.machine?.name,
                                                onArchived = {
                                                    close(screen)
                                                    app.sessions.refresh()
                                                },
                                                onSpecHandoff = { handoff -> navigate(stack.showSession(current.onSameMachine(handoff.sessionId))) },
                                            )
                                            val from = missionFrom
                                            if (from != null && from.sessionId == current.sessionId) {
                                                newMissionSheet(from.machineId, from.cwd)
                                            }
                                        }
                                    }
                                }
                                is Screen.Mission -> {
                                    val mission = screen.open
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
                                            onBack = { close(screen) },
                                            onOpenWorker = { navigate(stack.push(Screen.Session(OpenSession(mission.machineId, it.sessionId, it.name)))) },
                                            controls = remember { app.missions.controls(mission.machineId, mission.sessionId) },
                                            onOpenSession = { navigate(stack.push(Screen.Session(mission.onSameMachine(it)))) },
                                        )
                                    }
                                }
                                Screen.Missions -> saved.SaveableStateProvider("missions") {
                                    LifecycleStartEffect(Unit) {
                                        val hide = app.missions.show()
                                        onStopOrDispose { hide() }
                                    }
                                    Box {
                                        MissionsScreen(
                                            state = missions,
                                            onBack = { close(screen) },
                                            onMission = { navigate(stack.push(Screen.Mission(OpenSession(it.machineId, it.sessionId, it.title)))) },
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
                                }
                                Screen.AllSessions -> saved.SaveableStateProvider("all sessions") {
                                    AllSessionsScreen(
                                        sessions = sessions,
                                        machines = machines,
                                        search = search,
                                        onSearch = app.search::search,
                                        onRetry = app.search::retry,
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
                                        onAnswerPermission = { request, answer -> app.approvals.answer(request.machineId, request.requestId, answer) },
                                        onAnswerQuestion = { request, answer -> app.approvals.answer(request.machineId, request.requestId, answer) },
                                    )
                                }
                                Screen.Settings -> saved.SaveableStateProvider("settings") {
                                    SettingsScreen(
                                        settings = appSettings,
                                        dark = dark,
                                        onPickPreset = { app.settings.pickPreset(it, dark) },
                                        onDisableDynamicLoadingStatuses = app.settings::setDisableDynamicLoadingStatuses,
                                        onBack = { close(screen) },
                                    )
                                }
                            }
                        },
                        empty = { EmptyPane(onNewSession = startNewSession, canStart = online.isNotEmpty()) },
                        overlay = {
                            MachineSheet(
                                machine = machines.firstOrNull { it.machine.id == openMachine },
                                prefs = openMachine?.let(app.machines::prefsFor) ?: MachinePrefs(),
                                endpoint = openMachine?.let(app.machines::endpointOf),
                                onSave = { prefs -> openMachine?.let { app.machines.savePrefs(it, prefs) } },
                                onDismiss = { openMachine = null },
                            )
                            NewSessionSheet(
                                visible = newSession,
                                machines = online,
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
                        },
                    )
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

internal enum class MissionLanding { ListOnly, Open, OpenAndCloseOrigin }

/** Where a created mission leads. One whose sheet was dismissed while it started is only listed. */
internal fun missionLanding(sheetOpen: Boolean, origin: MissionOrigin?, onScreen: OpenSession?): MissionLanding = when {
    !sheetOpen -> MissionLanding.ListOnly
    origin != null && onScreen != null && onScreen.machineId == origin.machineId && onScreen.sessionId == origin.sessionId -> MissionLanding.OpenAndCloseOrigin
    else -> MissionLanding.Open
}
