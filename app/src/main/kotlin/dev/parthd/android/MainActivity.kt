package dev.parthd.android

import android.content.ActivityNotFoundException
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.AuthState
import dev.parthd.android.debug.export.ExportIntents
import dev.parthd.android.debug.export.HeaderFacts
import dev.parthd.android.debug.export.LogExporter
import dev.parthd.android.debug.export.MediaStoreDownloadSink
import dev.parthd.android.debug.export.Snapshots
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.signin.SignInScreen
import dev.parthd.android.ui.theme.FactoryTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as AnDroidApp
        @Suppress("DEPRECATION")
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val exporter = LogExporter(
            debug = app.debug,
            journal = app.journal,
            sections = listOf(
                "auth" to Snapshots.auth(app.auth),
                "machines" to Snapshots.machines(app.machines),
                "prefs" to Snapshots.prefs(app.machines),
                "app" to Snapshots.app(app.machines),
            ),
            probeTargets = app.machines::probeTargets,
            sink = MediaStoreDownloadSink.android(app),
            cacheDir = app.cacheDir,
            facts = HeaderFacts(
                packageName = packageName,
                versionName = packageInfo.versionName ?: "unknown",
                versionCode = PackageInfoCompat.getLongVersionCode(packageInfo),
                manufacturer = Build.MANUFACTURER,
                model = Build.MODEL,
                sdkInt = Build.VERSION.SDK_INT,
                release = Build.VERSION.RELEASE,
            ),
        )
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
                    val exportScope = rememberCoroutineScope()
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
                                exportScope.launch(Dispatchers.IO) { exporter.export() }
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

    private fun openInCustomTab(url: String): Boolean = try {
        CustomTabsIntent.Builder().setShowTitle(true).build().launchUrl(this, url.toUri())
        true
    } catch (e: ActivityNotFoundException) {
        false
    }
}
