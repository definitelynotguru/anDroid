package dev.parthd.android.settings

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.compositionLocalOf
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.stringPreferencesKey
import dev.parthd.android.ui.theme.Appearance
import dev.parthd.android.ui.theme.FACTORY
import dev.parthd.android.ui.theme.FactoryTheme
import dev.parthd.android.ui.theme.MIDNIGHT
import dev.parthd.android.ui.theme.presetById
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.retryWhen
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException

@Immutable
data class AppSettings(
    val appearance: Appearance = Appearance(),
    val disableDynamicLoadingStatuses: Boolean = false,
)

/** [state] is null until the file has been read once. */
class SettingsStore(private val store: DataStore<Preferences>, private val scope: CoroutineScope) {
    val state: StateFlow<AppSettings?> = store.data
        .retryWhen { cause, attempt ->
            if (cause !is IOException) return@retryWhen false
            if (attempt == 0L) emit(emptyPreferences())
            delay(READ_RETRY_MILLIS)
            true
        }
        .map(::read)
        .stateIn(scope, SharingStarted.Eagerly, null)

    fun pickPreset(id: String, dark: Boolean) = write { prefs ->
        val next = read(prefs).appearance.pick(id, dark)
        prefs[LIGHT] = next.light
        prefs[DARK] = next.dark
    }

    fun setDisableDynamicLoadingStatuses(disable: Boolean) = write { it[DISABLE_DYNAMIC_STATUSES] = disable }

    /** One queue for every write, so picks made in a row land in that order even on a pool of threads. */
    private val writes = Channel<suspend (MutablePreferences) -> Unit>(Channel.UNLIMITED)

    init {
        scope.launch {
            for (change in writes) {
                try {
                    store.edit(change)
                } catch (_: IOException) {
                    // An unwritable file leaves the choice unchanged on screen, since state follows only the file.
                }
            }
        }
    }

    private fun write(change: suspend (MutablePreferences) -> Unit) {
        writes.trySend(change)
    }

    private fun read(prefs: Preferences) = AppSettings(
        appearance = Appearance(
            light = presetById(prefs[LIGHT] ?: FACTORY, dark = false).id,
            dark = presetById(prefs[DARK] ?: MIDNIGHT, dark = true).id,
        ),
        disableDynamicLoadingStatuses = prefs[DISABLE_DYNAMIC_STATUSES] ?: false,
    )

    companion object {
        private const val READ_RETRY_MILLIS = 1_000L
        private val LIGHT = stringPreferencesKey("appearance.light.preset")
        private val DARK = stringPreferencesKey("appearance.dark.preset")
        private val DISABLE_DYNAMIC_STATUSES = booleanPreferencesKey("disableDynamicLoadingStatuses")

        fun open(scope: CoroutineScope, file: () -> File) = SettingsStore(
            PreferenceDataStoreFactory.create(corruptionHandler = ReplaceFileCorruptionHandler { emptyPreferences() }, scope = scope, produceFile = file),
            scope,
        )
    }
}

val LocalRotatePhrases = compositionLocalOf { true }

@Composable
fun AppTheme(settings: AppSettings, dark: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    FactoryTheme(dark = dark, appearance = settings.appearance) {
        CompositionLocalProvider(LocalRotatePhrases provides !settings.disableDynamicLoadingStatuses, content = content)
    }
}
