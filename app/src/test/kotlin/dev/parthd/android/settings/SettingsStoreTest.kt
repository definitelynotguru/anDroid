package dev.parthd.android.settings

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FACTORY
import dev.parthd.android.ui.theme.MIDNIGHT
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.CoroutineContext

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
        assertEquals(AppSettings(Appearance(FACTORY, MIDNIGHT), disableDynamicLoadingStatuses = false), store.await { true })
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
        assertEquals(AppSettings(Appearance(light = FACTORY, dark = "dracula"), disableDynamicLoadingStatuses = true), second.await { true })
        second.pickPreset("nord", dark = false)
        assertEquals(Appearance(light = "nord", dark = "nord"), second.await { it.appearance.light == "nord" }.appearance)
        runBlocking { secondScope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    private class FakeStore(override val data: Flow<Preferences>, private val write: () -> Preferences) : DataStore<Preferences> {
        override suspend fun updateData(transform: suspend (Preferences) -> Preferences): Preferences = write()
    }

    @Test
    fun aFailedWriteDoesNotCrashTheProcess() {
        val errors = Collections.synchronizedList(mutableListOf<Throwable>())
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineExceptionHandler { _, e -> errors += e })
        val store = SettingsStore(FakeStore(flowOf(emptyPreferences())) { throw IOException("disk full") }, scope)
        store.await { true }
        store.pickPreset("dracula", dark = true)
        store.setDisableDynamicLoadingStatuses(true)
        runBlocking { delay(500) }
        assertEquals(emptyList<Throwable>(), errors.toList())
        assertEquals(AppSettings(), store.state.value)
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    /** Runs the newest pending task first, as a busy pool may when two writes are launched together. */
    private class NewestFirst : CoroutineDispatcher() {
        private val tasks = ArrayDeque<Runnable>()

        override fun dispatch(context: CoroutineContext, block: Runnable) = synchronized(tasks) { tasks.addLast(block) }

        fun drain() {
            while (true) (synchronized(tasks) { tasks.removeLastOrNull() } ?: return).run()
        }
    }

    @Test
    fun presetsPickedInARowAreWrittenInTheOrderTheyWerePicked() {
        val file = MutableStateFlow(emptyPreferences())
        val disk = object : DataStore<Preferences> {
            override val data: Flow<Preferences> = file
            override suspend fun updateData(transform: suspend (Preferences) -> Preferences) = transform(file.value).also { file.value = it }
        }
        val dispatcher = NewestFirst()
        val store = SettingsStore(disk, CoroutineScope(SupervisorJob() + dispatcher))
        store.pickPreset("dracula", dark = true)
        store.pickPreset("nord", dark = true)
        dispatcher.drain()
        assertEquals("nord", file.value[stringPreferencesKey("appearance.dark.preset")])
    }

    @Test
    fun aFailedReadShowsDefaultsAndThenFollowsTheFile() {
        val reads = AtomicInteger()
        val saved = preferencesOf(stringPreferencesKey("appearance.dark.preset") to "dracula")
        val data = flow {
            if (reads.getAndIncrement() == 0) throw IOException("unreadable")
            emit(saved)
        }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = SettingsStore(FakeStore(data) { saved }, scope)
        assertEquals(AppSettings(), store.await { true })
        assertEquals(Appearance(light = FACTORY, dark = "dracula"), store.await { it.appearance.dark == "dracula" }.appearance)
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test
    fun aLegacyMidnightLightPresetResolvesToFactoryOnLoad() {
        val saved = preferencesOf(
            stringPreferencesKey("appearance.light.preset") to MIDNIGHT,
            stringPreferencesKey("appearance.dark.preset") to "dracula",
        )
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = SettingsStore(FakeStore(flowOf(saved)) { saved }, scope)
        assertEquals(Appearance(light = FACTORY, dark = "dracula"), store.await { true }.appearance)
        runBlocking { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }
}
