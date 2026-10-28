package dev.parthd.android.settings

import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.MIDNIGHT
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SettingsStoreTest {
    @get:Rule val folder = TemporaryFolder()

    private fun open(file: File): Pair<SettingsStore, CoroutineScope> {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        return SettingsStore.open(scope) { file } to scope
    }

    private fun SettingsStore.await(check: (AppSettings) -> Boolean): AppSettings = runBlocking {
        withTimeout(5_000) { state.filterNotNull().first(check) }
    }

    @Test
    fun aFreshInstallIsMidnightWithPhrasesOn() {
        val (store, scope) = open(File(folder.root, "settings.preferences_pb"))
        assertEquals(AppSettings(Appearance(MIDNIGHT, MIDNIGHT), disableDynamicLoadingStatuses = false), store.await { true })
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    // A new store over the same file is what the app builds after the process is recreated.
    @Test
    fun thePickedPresetAndTheSwitchSurviveRecreation() {
        val file = File(folder.root, "settings.preferences_pb")
        val (first, firstScope) = open(file)
        first.await { true }
        first.pickPreset("dracula", dark = true)
        first.await { it.appearance.dark == "dracula" }
        first.setDisableDynamicLoadingStatuses(true)
        first.await { it.disableDynamicLoadingStatuses }
        runBlocking { firstScope.coroutineContext[Job]!!.cancelAndJoin() }

        val (second, secondScope) = open(file)
        assertEquals(AppSettings(Appearance(light = MIDNIGHT, dark = "dracula"), disableDynamicLoadingStatuses = true), second.await { true })
        second.pickPreset("nord", dark = false)
        assertEquals(Appearance(light = "nord", dark = "nord"), second.await { it.appearance.light == "nord" }.appearance)
        runBlocking { secondScope.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
