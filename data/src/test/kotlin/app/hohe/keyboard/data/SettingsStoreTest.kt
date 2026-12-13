package app.hohe.keyboard.data

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import app.hohe.keyboard.core.settings.HandwritingSpeed
import app.hohe.keyboard.core.settings.KeyboardSettings
import app.hohe.keyboard.core.settings.ThemeId
import app.hohe.keyboard.core.settings.TypingLanguage
import app.hohe.keyboard.core.settings.TypingStyle
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.lang.reflect.Modifier
import java.util.concurrent.atomic.AtomicBoolean

class SettingsStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private val scopes = mutableListOf<CoroutineScope>()

    private val file: File by lazy { File(tmp.root, "datastore/settings.preferences_pb") }

    @After
    fun tearDown() {
        closeAll()
    }

    private fun closeAll() {
        runBlocking { scopes.forEach { it.coroutineContext[Job]!!.cancelAndJoin() } }
        scopes.clear()
    }

    /** DataStore allows one active instance per file: close the previous one before reopening. */
    private fun open(): DataStoreSettingsStore {
        closeAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        return DataStoreSettingsStore.create({ file }, scope)
    }

    private fun DataStoreSettingsStore.awaitValue(expected: KeyboardSettings): KeyboardSettings =
        runBlocking { withTimeout(5_000) { settings.first { it == expected } } }

    @Test
    fun nonDefaultFixtureDiffersFromDefaultInEveryField() {
        val fields = settingsFields()
        val defaults = KeyboardSettings()
        for (f in fields) {
            assertNotEquals("field ${f.name} must be non-default in fixture", f.get(defaults), f.get(NON_DEFAULT))
        }
        assertEquals("fixture must already be sanitized", NON_DEFAULT, NON_DEFAULT.sanitized())
        assertEquals("one persisted key per field", fields.size, SettingsCodec.allKeys.size)
        assertEquals(
            "keys are unique",
            fields.size,
            SettingsCodec.allKeys
                .map { it.name }
                .toSet()
                .size,
        )
    }

    @Test
    fun startsWithDefaults() {
        val store = open()
        assertEquals(KeyboardSettings(), store.settings.value)
    }

    @Test
    fun everyFieldRoundTripsThroughDisk() =
        runBlocking {
            val store = open()
            store.update { NON_DEFAULT }
            assertEquals(NON_DEFAULT, store.settings.value)

            val reopened = open()
            assertEquals(NON_DEFAULT, reopened.awaitValue(NON_DEFAULT))
        }

    @Test
    fun updateTransformsCurrentValueAndSanitizes() =
        runBlocking {
            val store = open()
            store.update { it.copy(sound = true) }
            store.update { it.copy(heightMultiplier = 5f, longPressDelayMs = 10) }
            val v = store.settings.value
            assertTrue(v.sound)
            assertEquals(KeyboardSettings.HEIGHT_MAX, v.heightMultiplier)
            assertEquals(KeyboardSettings.LONG_PRESS_MIN_MS, v.longPressDelayMs)
        }

    @Test
    fun resetRestoresDefaultsOnDisk() =
        runBlocking {
            val store = open()
            store.update { NON_DEFAULT }
            store.reset()
            assertEquals(KeyboardSettings(), store.settings.value)

            val reopened = open()
            // An identity update reads the file, so the value below comes from disk.
            reopened.update { it }
            assertEquals(KeyboardSettings(), reopened.settings.value)
        }

    private fun openWithClock(clock: () -> Long): DataStoreSettingsStore {
        closeAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        return DataStoreSettingsStore.create({ file }, scope, clock)
    }

    private fun DataStoreSettingsStore.loadedClipState(): ClipboardSettingState =
        runBlocking { withTimeout(5_000) { clipboardState.first { it != null }!! } }

    @Test
    fun clipboardStateLoadsFromDiskWithNoStampByDefault() {
        val store = open()
        assertEquals(ClipboardSettingState(enabled = true, enabledSinceMs = 0L), store.loadedClipState())
    }

    @Test
    fun turningClipboardOnStampsTimeAndTurningOffKeepsIt() =
        runBlocking {
            var now = 1_000L
            val store = openWithClock { now }
            store.update { it.copy(clipboardEnabled = false) }
            assertEquals(ClipboardSettingState(false, 0L), store.clipboardState.value)

            now = 5_000L
            store.update { it.copy(clipboardEnabled = true) }
            assertEquals(ClipboardSettingState(true, 5_000L), store.clipboardState.value)

            // On to on does not move the stamp.
            now = 6_000L
            store.update { it.copy(sound = true) }
            assertEquals(5_000L, store.clipboardState.value!!.enabledSinceMs)

            // On to off keeps the stamp.
            store.update { it.copy(clipboardEnabled = false) }
            assertEquals(ClipboardSettingState(false, 5_000L), store.clipboardState.value)

            // Survives a reopen, as when the keyboard process starts later.
            val reopened = openWithClock { now }
            assertEquals(ClipboardSettingState(false, 5_000L), reopened.loadedClipState())
        }

    @Test
    fun resetKeepsStampAndStampsWhenItTurnsClipboardBackOn() =
        runBlocking {
            var now = 1_000L
            val store = openWithClock { now }
            store.update { it.copy(clipboardEnabled = false) }
            now = 2_000L
            store.update { it.copy(clipboardEnabled = true) }
            now = 3_000L
            store.reset()
            assertEquals(ClipboardSettingState(true, 2_000L), store.clipboardState.value)

            store.update { it.copy(clipboardEnabled = false) }
            now = 4_000L
            // Reset turns history back on (default), so it stamps.
            store.reset()
            assertEquals(ClipboardSettingState(true, 4_000L), store.clipboardState.value)
        }

    @Test
    fun readFailureLeavesClipboardDisabled() {
        // Regression: an I/O error on read must not publish the default (enabled = true).
        val failing =
            object : DataStore<Preferences> {
                override val data: Flow<Preferences> = flow { throw IOException("disk") }

                override suspend fun updateData(transform: suspend (t: Preferences) -> Preferences): Preferences = throw IOException("disk")
            }
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        val store = DataStoreSettingsStore(failing, scope)
        val st = store.loadedClipState()
        assertFalse(st.enabled)
        assertFalse(store.settings.value.clipboardEnabled)
        // Other settings keep their defaults.
        assertEquals(KeyboardSettings().copy(clipboardEnabled = false), store.settings.value)
    }

    @Test
    fun corruptFileLeavesClipboardDisabledUntilTurnedOn() =
        runBlocking {
            file.parentFile!!.mkdirs()
            file.writeBytes(byteArrayOf(0x7F, 0x01, 0x02, 0x03, 0x04))
            var now = 9_000L
            val store = openWithClock { now }
            assertFalse(store.loadedClipState().enabled)

            // An unrelated write does not turn capture on.
            store.update { it.copy(sound = true) }
            assertFalse(store.clipboardState.value!!.enabled)

            // The user turning it on does, and stamps the time.
            now = 10_000L
            store.update { it.copy(clipboardEnabled = true) }
            assertEquals(ClipboardSettingState(true, 10_000L), store.clipboardState.value)
        }

    @Test
    fun unknownEnumNamesReadAsDefaults() {
        val prefs =
            preferencesOf(
                stringPreferencesKey("theme_selected") to "NO_SUCH_THEME",
                stringPreferencesKey("typing_language") to "KLINGON",
                stringPreferencesKey("handwriting_speed_name") to "",
            )
        val v = SettingsCodec.decode(prefs)
        assertEquals(ThemeId.AUTO, v.theme)
        assertEquals(TypingLanguage.AMHARIC, v.language)
        assertEquals(HandwritingSpeed.NORMAL, v.handwritingSpeed)
    }

    /** Writes [entries] straight to the file, as an app build without schema versioning did. */
    private fun writeRaw(vararg entries: Preferences.Pair<*>) {
        closeAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        val raw = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        runBlocking { raw.edit { p -> p.putAll(*entries) } }
        closeAll()
    }

    /** Reads the file without migrations. */
    private fun readRaw(): Preferences {
        closeAll()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        scopes += scope
        val raw = PreferenceDataStoreFactory.create(scope = scope, produceFile = { file })
        return runBlocking { raw.data.first() }.also { closeAll() }
    }

    @Test
    fun upgradeFromUnversionedDataTurnsTheNumberRowOnOnce() =
        runBlocking {
            // pre-upgrade data: every key was written, so number_row=false is the old default
            writeRaw(
                booleanPreferencesKey("number_row") to false,
                booleanPreferencesKey("sound") to true,
            )
            val store = open()
            // an identity update reads the file, so the value below comes from disk
            store.update { it }
            assertTrue(store.settings.value.numberRow)
            assertTrue("other settings are kept", store.settings.value.sound)
            assertEquals(SettingsCodec.SCHEMA_VERSION, readRaw()[SettingsCodec.SCHEMA])

            // the user turns it off after the upgrade: it stays off
            val again = open()
            again.update { it.copy(numberRow = false) }
            val reopened = open()
            reopened.update { it }
            assertFalse(reopened.settings.value.numberRow)
        }

    @Test
    fun versionedDataWithNumberRowOffStaysOff() =
        runBlocking {
            writeRaw(
                booleanPreferencesKey("number_row") to false,
                SettingsCodec.SCHEMA to SettingsCodec.SCHEMA_VERSION,
            )
            val store = open()
            store.update { it }
            assertFalse(store.settings.value.numberRow)
        }

    @Test
    fun freshInstallHasTheNumberRowOnAndNeedsNoMigration() =
        runBlocking {
            val store = open()
            assertTrue(store.settings.value.numberRow)
            store.update { it }
            assertTrue(store.settings.value.numberRow)
            assertFalse(SettingsCodec.needsMigration(preferencesOf()))
            assertEquals(SettingsCodec.SCHEMA_VERSION, readRaw()[SettingsCodec.SCHEMA])
        }

    @Test
    fun upgradeMigrationDoesNotStampClipboard() =
        runBlocking {
            writeRaw(
                booleanPreferencesKey("number_row") to false,
                booleanPreferencesKey("clipboard_enabled") to true,
            )
            val store = openWithClock { 7_000L }
            store.update { it }
            assertTrue(store.settings.value.numberRow)
            // Clipboard was already on before the upgrade: the migration is not an off to on change.
            assertEquals(ClipboardSettingState(true, 0L), store.clipboardState.value)
        }

    @Test
    fun migrationIsSkippedAfterAFailedRead() =
        runBlocking {
            val unversioned = preferencesOf(booleanPreferencesKey("number_row") to false)
            val failed = DataStoreSettingsStore.schemaMigrationUnlessReadFailed(AtomicBoolean(true))
            val ok = DataStoreSettingsStore.schemaMigrationUnlessReadFailed(AtomicBoolean(false))
            assertFalse(failed.shouldMigrate(unversioned))
            assertTrue(ok.shouldMigrate(unversioned))
            // A corrupt file is replaced with empty preferences, which never migrate.
            assertFalse(ok.shouldMigrate(preferencesOf()))
        }

    @Test
    fun encodeAlwaysWritesTheSchemaVersion() {
        val p = preferencesOf().toMutablePreferences()
        SettingsCodec.encode(NON_DEFAULT, p)
        assertEquals(SettingsCodec.SCHEMA_VERSION, p[SettingsCodec.SCHEMA])
        assertFalse(SettingsCodec.needsMigration(p))
        assertEquals(NON_DEFAULT, SettingsCodec.decode(SettingsCodec.migrate(p)))
    }

    private fun settingsFields() =
        KeyboardSettings::class.java.declaredFields.filterNot { Modifier.isStatic(it.modifiers) }.onEach {
            it.isAccessible =
                true
        }

    companion object {
        val NON_DEFAULT =
            KeyboardSettings(
                heightMultiplier = 1.12f,
                keyTextSize = 1.3f,
                bottomSpaceDp = 24,
                keyBorders = false,
                sound = true,
                soundLevel = 80,
                vibrate = false,
                vibrationMs = 20,
                emojiRow = false,
                emojiSuggestions = false,
                numberRow = false,
                longPressForSymbols = false,
                longPressDelayMs = 500,
                selectSuggestionWithSpace = false,
                amharicPredictions = false,
                autoSpacePunctuation = false,
                autoCap = false,
                doubleSpacePeriod = true,
                keyPopup = false,
                nextWordSuggestions = false,
                handwritingSpeed = HandwritingSpeed.FAST,
                spaceCursorControl = false,
                swipeToDelete = false,
                swipeTyping = false,
                highContrast = true,
                highContrastTheme = ThemeId.HC_WHITE,
                theme = ThemeId.BUNA,
                photoBrightness = 0.5f,
                language = TypingLanguage.ENGLISH,
                typingStyle = TypingStyle.HANDWRITING,
                clipboardEnabled = false,
                handwritingOptIn = true,
            )
    }
}
