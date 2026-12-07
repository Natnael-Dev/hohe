package app.hohe.keyboard.data

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.core.DataStore
import androidx.datastore.core.handlers.ReplaceFileCorruptionHandler
import androidx.datastore.preferences.core.MutablePreferences
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.emptyPreferences
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import app.hohe.keyboard.core.settings.KeyboardSettings
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * [SettingsStore] backed by Preferences DataStore (file `datastore/settings.preferences_pb`,
 * backed up, see `res/xml/backup_rules.xml`). [settings] starts with the defaults and follows the
 * file; [update] and [reset] are atomic DataStore edits and are visible in [settings] on return.
 *
 * Besides the [SettingsCodec] keys, the file holds [CLIPBOARD_ENABLED_SINCE]: the time clipboard
 * history was last turned on, stamped in the same edit that turns it on (from the keyboard or the
 * app), and kept when history is turned off or settings are reset.
 *
 * If the file cannot be read (I/O error) or was corrupt and replaced, the other settings fall back
 * to their defaults as before, but clipboard history reads as off: a read failure never turns
 * capture on. It stays off until a successful write (the user turning it on, or a reset).
 */
class DataStoreSettingsStore internal constructor(
    private val dataStore: DataStore<Preferences>,
    scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
    private val readFailed: AtomicBoolean = AtomicBoolean(false),
) : SettingsStore {
    private val state = MutableStateFlow(KeyboardSettings())
    override val settings: StateFlow<KeyboardSettings> = state.asStateFlow()

    private val clipState = MutableStateFlow<ClipboardSettingState?>(null)
    override val clipboardState: StateFlow<ClipboardSettingState?> = clipState.asStateFlow()

    init {
        scope.launch {
            dataStore.data
                .catch { e ->
                    if (e !is IOException) throw e
                    readFailed.set(true)
                    emit(emptyPreferences())
                }.collect { publish(it) }
        }
    }

    override suspend fun update(transform: (KeyboardSettings) -> KeyboardSettings) {
        val written =
            dataStore.edit { prefs ->
                val previous = clipboardSafe(SettingsCodec.decode(prefs))
                val next = transform(previous).sanitized()
                SettingsCodec.encode(next, prefs)
                stampClipboardOn(previous, next, prefs)
            }
        // The write succeeded, so the file now holds real values, the clipboard setting included.
        readFailed.set(false)
        publish(written)
    }

    override suspend fun reset() {
        val written =
            dataStore.edit { prefs ->
                val previous = clipboardSafe(SettingsCodec.decode(prefs))
                val since = prefs[CLIPBOARD_ENABLED_SINCE]
                prefs.clear()
                if (since != null) prefs[CLIPBOARD_ENABLED_SINCE] = since
                // Keep the file versioned so the one-time upgrade migration cannot run again after a reset.
                prefs[SettingsCodec.SCHEMA] = SettingsCodec.SCHEMA_VERSION
                stampClipboardOn(previous, SettingsCodec.decode(prefs), prefs)
            }
        readFailed.set(false)
        publish(written)
    }

    /** After a failed or corrupt read, clipboard history counts as off; other settings keep defaults. */
    private fun clipboardSafe(s: KeyboardSettings): KeyboardSettings = if (readFailed.get()) s.copy(clipboardEnabled = false) else s

    /** Off to on stamps the time; on to off keeps the old stamp. */
    private fun stampClipboardOn(
        previous: KeyboardSettings,
        next: KeyboardSettings,
        prefs: MutablePreferences,
    ) {
        if (!previous.clipboardEnabled && next.clipboardEnabled) prefs[CLIPBOARD_ENABLED_SINCE] = nowMs()
    }

    private fun publish(prefs: Preferences) {
        val decoded = clipboardSafe(SettingsCodec.decode(prefs))
        state.value = decoded
        clipState.value = ClipboardSettingState(decoded.clipboardEnabled, prefs[CLIPBOARD_ENABLED_SINCE] ?: 0L)
    }

    companion object {
        /** DataStore name; the file is `files/datastore/settings.preferences_pb`. */
        const val FILE_NAME = "settings"

        /** Path relative to `filesDir`, as listed in the backup rules. */
        const val BACKUP_PATH = "datastore/$FILE_NAME.preferences_pb"

        /** Not a keyboard setting, so not in [SettingsCodec]; see the class comment. */
        internal val CLIPBOARD_ENABLED_SINCE = longPreferencesKey("clipboard_enabled_since_ms")

        internal fun create(context: Context): DataStoreSettingsStore {
            val appContext = context.applicationContext
            return create(
                file = { appContext.preferencesDataStoreFile(FILE_NAME) },
                scope = CoroutineScope(SupervisorJob() + Dispatchers.IO),
            )
        }

        internal fun create(
            file: () -> File,
            scope: CoroutineScope,
            nowMs: () -> Long = System::currentTimeMillis,
        ): DataStoreSettingsStore {
            val readFailed = AtomicBoolean(false)
            val store =
                PreferenceDataStoreFactory.create(
                    corruptionHandler =
                        ReplaceFileCorruptionHandler {
                            readFailed.set(true)
                            emptyPreferences()
                        },
                    migrations = listOf(schemaMigrationUnlessReadFailed(readFailed)),
                    scope = scope,
                    produceFile = file,
                )
            return DataStoreSettingsStore(store, scope, nowMs, readFailed)
        }

        /**
         * [SettingsCodec.schemaMigration], skipped after a failed or corrupt read: a replaced file
         * is empty and must stay "unknown" (clipboard off, defaults), not be stamped as migrated.
         * The migration only sets the number row and schema, so it never changes the clipboard
         * setting and never looks like an off to on change to [update].
         */
        internal fun schemaMigrationUnlessReadFailed(readFailed: AtomicBoolean): DataMigration<Preferences> =
            object : DataMigration<Preferences> {
                override suspend fun shouldMigrate(currentData: Preferences): Boolean =
                    !readFailed.get() && SettingsCodec.schemaMigration.shouldMigrate(currentData)

                override suspend fun migrate(currentData: Preferences): Preferences = SettingsCodec.schemaMigration.migrate(currentData)

                override suspend fun cleanUp() = SettingsCodec.schemaMigration.cleanUp()
            }
    }
}
