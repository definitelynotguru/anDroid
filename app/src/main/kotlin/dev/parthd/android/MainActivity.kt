package dev.parthd.android

import android.content.ActivityNotFoundException
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.core.net.toUri
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import dev.parthd.android.auth.AuthState
import dev.parthd.android.home.HomeScreen
import dev.parthd.android.machines.MachinePrefs
import dev.parthd.android.machines.MachineSheet
import dev.parthd.android.signin.SignInScreen
import dev.parthd.android.ui.theme.FactoryTheme

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        val app = application as AnDroidApp
        setContent {
            FactoryTheme {
                val authState by app.auth.state.collectAsStateWithLifecycle()
                if (authState is AuthState.SignedIn) {
                    val machines by app.machines.machines.collectAsStateWithLifecycle()
                    val loaded by app.machines.loaded.collectAsStateWithLifecycle()
                    val notice by app.machines.notice.collectAsStateWithLifecycle()
                    var openMachine by rememberSaveable { mutableStateOf<String?>(null) }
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
