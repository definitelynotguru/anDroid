package dev.parthd.android

import android.Manifest
import android.content.ActivityNotFoundException
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.AuthState
import dev.parthd.android.debug.export.ExportIntents
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.sessions.SessionScreen
import dev.parthd.android.sessions.SessionsState
import dev.parthd.android.signin.SignInScreen
import dev.parthd.android.ui.theme.FactoryTheme

class MainActivity : ComponentActivity() {
    // Denied still exports: the sink then fails with a message that says what to allow.
    private val storagePermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        (application as AnDroidApp).exportLogs()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as AnDroidApp
        val exporter = app.exporter
        setContent {
            FactoryTheme {
                val authState by app.auth.state.collectAsStateWithLifecycle()
                if (authState is AuthState.SignedIn) {
                    val machines by app.machines.machines.collectAsStateWithLifecycle()
                    val loaded by app.machines.loaded.collectAsStateWithLifecycle()
                    val notice by app.machines.notice.collectAsStateWithLifecycle()
                    var openMachine by rememberSaveable { mutableStateOf<String?>(null) }
                    val exportState by exporter.state.collectAsStateWithLifecycle()
                    var exportOpenUnhandled by rememberSaveable { mutableStateOf(false) }
                    val sessions by app.sessions.state.collectAsStateWithLifecycle()
                    var openSession by rememberSaveable(stateSaver = OpenSession.Saver) { mutableStateOf<OpenSession?>(null) }
                    val current = openSession
                    // Keeps Home's scroll position and expanded projects while a session is open.
                    val saved = rememberSaveableStateHolder()
                    if (current != null) {
                        BackHandler { openSession = null }
                        val liveTitle = (sessions as? SessionsState.Loaded)?.groups
                            ?.firstNotNullOfOrNull { group -> group.sessions.firstOrNull { it.machineId == current.machineId && it.id == current.sessionId } }
                            ?.title
                        SessionScreen(
                            title = liveTitle ?: current.title,
                            sessionId = current.sessionId,
                            load = { app.sessions.history(current.machineId, current.sessionId) },
                            onBack = { openSession = null },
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
                                onLogOut = app.auth::signOut,
                                sessions = sessions,
                                onSession = { openSession = OpenSession(it.machineId, it.id, it.title) },
                            )
                            val selected = machines.firstOrNull { it.machine.id == openMachine }
                            MachineSheet(
                                machine = selected,
                                prefs = openMachine?.let(app.machines::prefsFor) ?: MachinePrefs(),
                                endpoint = openMachine?.let(app.machines::endpointOf),
                                onSave = { prefs -> openMachine?.let { app.machines.savePrefs(it, prefs) } },
                                onDismiss = { openMachine = null },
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

    /** Below API 29 the export goes to public Downloads, which needs the runtime storage grant. */
    private fun needsStoragePermission(): Boolean =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.Q &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED

    private fun openInCustomTab(url: String): Boolean = try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, url.toUri())
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}

/** The session on screen. Saved across rotation and process death as three strings. */
private data class OpenSession(val machineId: String, val sessionId: String, val title: String) {
    companion object {
        val Saver = Saver<OpenSession?, ArrayList<String>>(
            save = { it?.let { open -> arrayListOf(open.machineId, open.sessionId, open.title) } },
            restore = { OpenSession(it[0], it[1], it[2]) },
        )
    }
}
