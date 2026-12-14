package app.hohe.keyboard

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Intent
import android.content.res.Configuration
import android.inputmethodservice.InputMethodService
import android.os.SystemClock
import android.text.Html
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.Toast
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.platform.ViewCompositionStrategy
import androidx.core.content.FileProvider
import androidx.core.view.inputmethod.EditorInfoCompat
import androidx.core.view.inputmethod.InputConnectionCompat
import androidx.core.view.inputmethod.InputContentInfoCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.savedstate.SavedStateRegistry
import androidx.savedstate.SavedStateRegistryController
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import app.hohe.keyboard.core.clipboard.ClipAction
import app.hohe.keyboard.core.clipboard.ClipCapture
import app.hohe.keyboard.core.clipboard.ClipSnapshot
import app.hohe.keyboard.core.engine.SwipeTrace
import app.hohe.keyboard.core.field.FieldPolicy
import app.hohe.keyboard.core.field.SuggestMode
import app.hohe.keyboard.core.ime.ImeHost
import app.hohe.keyboard.core.ime.InputController
import app.hohe.keyboard.core.ime.KeyboardUiState
import app.hohe.keyboard.core.ime.Panel
import app.hohe.keyboard.core.ime.StripItem
import app.hohe.keyboard.core.layout.KeyCodes
import app.hohe.keyboard.core.layout.KeyboardPage
import app.hohe.keyboard.core.settings.KeyboardSettings
import app.hohe.keyboard.core.theme.KeyboardTheme
import app.hohe.keyboard.core.theme.KeyboardThemes
import app.hohe.keyboard.core.time.Clock
import app.hohe.keyboard.data.HoheData
import app.hohe.keyboard.data.PersonalDataStore
import app.hohe.keyboard.data.SettingsStore
import app.hohe.keyboard.ime.AndroidEditor
import app.hohe.keyboard.ime.EmojiRowView
import app.hohe.keyboard.ime.EngineHost
import app.hohe.keyboard.ime.InputRootLayout
import app.hohe.keyboard.ime.KeyActionListener
import app.hohe.keyboard.ime.KeyFeedback
import app.hohe.keyboard.ime.KeyboardView
import app.hohe.keyboard.ime.PopupOverlay
import app.hohe.keyboard.ime.StripListener
import app.hohe.keyboard.ime.StripView
import app.hohe.keyboard.ime.ToolbarAction
import app.hohe.keyboard.ime.VoiceInput
import app.hohe.keyboard.ime.panels.ImePanels
import app.hohe.keyboard.ime.panels.PanelCallbacks
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

/**
 * Lifecycle adapter for the keyboard (keyboard-engine-architecture §8). Typing rules live in
 * [InputController]; this class only connects Android callbacks, views, storage and engines.
 */
class HoheInputMethodService :
    InputMethodService(),
    LifecycleOwner,
    SavedStateRegistryOwner,
    ImeHost,
    KeyActionListener,
    StripListener {
    private val lifecycleRegistry = LifecycleRegistry(this)
    private val savedState = SavedStateRegistryController.create(this)
    override val lifecycle: Lifecycle get() = lifecycleRegistry
    override val savedStateRegistry: SavedStateRegistry get() = savedState.savedStateRegistry

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private lateinit var settingsStore: SettingsStore
    private lateinit var personal: PersonalDataStore
    private lateinit var engines: EngineHost
    private lateinit var editor: AndroidEditor
    private lateinit var controller: InputController
    private lateinit var feedback: KeyFeedback
    private lateinit var voice: VoiceInput

    private var root: FrameLayout? = null
    private var strip: StripView? = null
    private var emojiRow: EmojiRowView? = null
    private var keyboard: KeyboardView? = null
    private var panelView: ComposeView? = null
    private var shownPanel = Panel.NONE

    private var settings = KeyboardSettings()
    private var theme: KeyboardTheme = KeyboardThemes.DAYLIGHT
    private var clipboardManager: ClipboardManager? = null
    private val clipListener = ClipboardManager.OnPrimaryClipChangedListener { captureClip() }

    /** Timestamp of the last clip the listener or catch-up judged, persisted so a clip is judged once. */
    private var lastSeenClipTs = ClipCapture.NO_CLIP

    /** Description key of the last judged clip that had no timestamp, persisted. */
    private var lastUnknownClipKey: String? = null

    /** True when the last read was denied by the platform; the panel then asks to copy again. */
    private val clipReadBlocked = MutableStateFlow(false)

    override fun onCreate() {
        super.onCreate()
        savedState.performRestore(null)
        lifecycleRegistry.currentState = Lifecycle.State.CREATED
        settingsStore = HoheData.settings(this)
        personal = HoheData.personal(this)
        engines = EngineHost(this).also { it.preload() }
        editor = AndroidEditor(this)
        feedback = KeyFeedback(this)
        voice = VoiceInput(this) { text -> controller.onText(text) }
        controller =
            InputController(
                editor = editor,
                host = this,
                clock = UptimeClock,
                engines = engines,
                userData = { personal },
                scheduler = engines,
                onLanguageChanged = { lang -> scope.launch { settingsStore.update { it.copy(language = lang) } } },
            )
        controller.listener = { render(it) }
        settings = settingsStore.settings.value
        theme = resolveTheme(settings)
        controller.applySettings(settings)
        // Clipboard state is loaded before the settings collect, which uses it on its first value.
        clipboardManager = getSystemService(CLIPBOARD_SERVICE) as? ClipboardManager
        clipboardManager?.addPrimaryClipChangedListener(clipListener)
        loadClipState(clipboardManager)
        scope.launch {
            settingsStore.settings.collect { s ->
                settings = s
                theme = resolveTheme(s)
                controller.applySettings(s)
            }
        }
        scope.launch {
            // History turned on while this process runs: the current clip was met while it was off.
            // (Turned on while the process was dead: the store's enabledSinceMs stamp covers it.)
            var previous: Boolean? = null
            settingsStore.clipboardState.collect { st ->
                if (st == null) return@collect
                if (ClipCapture.historyTurnedOn(previous, st.enabled)) markCurrentClipSeen()
                previous = st.enabled
            }
        }
        scope.launch { personal.emojiRecents.collect { emojiRow?.bind(visibleRecents(it), theme) } }
    }

    override fun onCreateInputView(): View {
        window.window?.decorView?.let { decor ->
            decor.setViewTreeLifecycleOwner(this)
            decor.setViewTreeSavedStateRegistryOwner(this)
        }
        val overlayView = PopupOverlay(this)
        val stripView = StripView(this).also { it.listener = this }
        val row =
            EmojiRowView(this).also {
                it.onEmoji = { e ->
                    controller.onText(e)
                    recordEmoji(e)
                }
                it.onMore = { controller.openPanel(Panel.EMOJI) }
            }
        val kb = KeyboardView(this, overlayView).also { it.listener = this }
        val panel =
            ComposeView(this).apply {
                setViewCompositionStrategy(ViewCompositionStrategy.DisposeOnDetachedFromWindow)
                visibility = View.GONE
            }
        val keyArea =
            FrameLayout(this).apply {
                addView(kb, FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT))
                addView(panel, FrameLayout.LayoutParams(MATCH, MATCH))
            }
        val column =
            LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(stripView)
                addView(row)
                addView(keyArea)
            }
        val frame = InputRootLayout(this, column, overlayView)
        root = frame
        strip = stripView
        emojiRow = row
        keyboard = kb
        panelView = panel
        shownPanel = Panel.NONE
        row.bind(visibleRecents(personal.emojiRecents.value), theme)
        render(controller.state)
        return frame
    }

    override fun onStartInputView(
        info: EditorInfo,
        restarting: Boolean,
    ) {
        super.onStartInputView(info, restarting)
        lifecycleRegistry.currentState = Lifecycle.State.RESUMED
        editor.resetTracking()
        editor.selStart = info.initialSelStart
        editor.selEnd = info.initialSelEnd
        theme = resolveTheme(settings)
        voice.refreshAvailability()
        controller.voiceAvailable = voice.available
        controller.startInput(FieldPolicy.classify(info.inputType, info.imeOptions))
        catchUpClip()
    }

    override fun onFinishInputView(finishingInput: Boolean) {
        // Leaving a field that forbids capture: whatever is on the clipboard now was met there, so it
        // is marked seen (description only) and a later catch-up in a normal field never saves it.
        if (!controller.policy.clipboardCapture) markCurrentClipSeen()
        controller.finishInput()
        voice.cancel()
        lifecycleRegistry.currentState = Lifecycle.State.STARTED
        super.onFinishInputView(finishingInput)
    }

    override fun onUpdateSelection(
        oldSelStart: Int,
        oldSelEnd: Int,
        newSelStart: Int,
        newSelEnd: Int,
        candidatesStart: Int,
        candidatesEnd: Int,
    ) {
        super.onUpdateSelection(oldSelStart, oldSelEnd, newSelStart, newSelEnd, candidatesStart, candidatesEnd)
        editor.selStart = newSelStart
        editor.selEnd = newSelEnd
        editor.composingStart = candidatesStart
        editor.composingEnd = candidatesEnd
        val ownEdit = editor.consumeOwnSelectionUpdate()
        val composing = controller.composingText.isNotEmpty()
        if (composing) {
            // While composing, the composing region is the ground truth: the cursor must sit at its end.
            val atComposingEnd = candidatesEnd >= 0 && candidatesEnd == newSelEnd && newSelStart == newSelEnd
            if (!atComposingEnd && !(ownEdit && candidatesEnd < 0)) controller.onExternalCursorMove()
            return
        }
        if (!ownEdit) controller.onExternalCursorMove()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        theme = resolveTheme(settings)
        render(controller.state)
    }

    override fun onEvaluateFullscreenMode(): Boolean = false

    override fun onDestroy() {
        clipboardManager?.removePrimaryClipChangedListener(clipListener)
        voice.cancel()
        scope.cancel()
        engines.shutdown()
        lifecycleRegistry.currentState = Lifecycle.State.DESTROYED
        super.onDestroy()
    }

    // ---- rendering ----

    private fun resolveTheme(s: KeyboardSettings): KeyboardTheme {
        val night = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
        return KeyboardThemes.resolve(s.theme, night == Configuration.UI_MODE_NIGHT_YES, s.highContrast, s.highContrastTheme)
    }

    private fun render(state: KeyboardUiState) {
        val kb = keyboard ?: return
        strip?.bind(state, theme)
        kb.bind(state, settings, theme)
        val rowEligible =
            settings.emojiRow &&
                state.page == KeyboardPage.LETTERS &&
                controller.policy.suggestions != SuggestMode.OFF
        emojiRow?.visibility = if (rowEligible && state.panel == Panel.NONE) View.VISIBLE else View.GONE
        emojiRow?.bind(visibleRecents(personal.emojiRecents.value), theme)
        root?.setBackgroundColor(theme.background)
        renderPanel(state, kb, if (rowEligible) (EmojiRowView.HEIGHT_DP * resources.displayMetrics.density).toInt() else 0)
    }

    private fun renderPanel(
        state: KeyboardUiState,
        kb: KeyboardView,
        rowHeight: Int,
    ) {
        val panel = panelView ?: return
        if (state.panel == Panel.NONE) {
            if (shownPanel != Panel.NONE) {
                panel.visibility = View.GONE
                kb.visibility = View.VISIBLE
                shownPanel = Panel.NONE
            }
            return
        }
        // The panel takes the key area plus the (now hidden) emoji row, so the keyboard keeps its
        // height and the host app does not relayout.
        val h = (if (kb.height > 0) kb.height else kb.measuredHeight) + rowHeight
        panel.layoutParams = panel.layoutParams.apply { height = h }
        if (shownPanel != state.panel) {
            val callbacks = panelCallbacks()
            val target = state.panel
            val language = state.language
            panel.setContent {
                ImePanels(target, theme, language, personal, engines, settingsStore.settings, clipReadBlocked, voice.available, callbacks)
            }
            shownPanel = target
        }
        panel.visibility = View.VISIBLE
        kb.visibility = View.INVISIBLE
    }

    private fun panelCallbacks() =
        PanelCallbacks(
            onText = { text, isEmoji ->
                controller.onText(text)
                if (isEmoji) recordEmoji(text)
            },
            onDelete = { controller.onKey(KeyCodes.DELETE) },
            onSpace = { controller.onKey(KeyCodes.SPACE) },
            onClose = { controller.closePanel() },
            onLanguage = { controller.chooseLanguage(it) },
            onVoice = {
                controller.closePanel()
                startVoiceInput()
            },
            onOpenApp = { section -> openApp(section) },
            onClipboardEnabled = { on -> scope.launch { settingsStore.update { it.copy(clipboardEnabled = on) } } },
            onGif = { file -> commitGif(file) },
        )

    /**
     * Shares a saved GIF with the field via commitContent. Editors that do not accept image/gif
     * get a short message instead of a silent drop.
     */
    private fun commitGif(file: java.io.File) {
        val ic = currentInputConnection ?: return
        val info = currentInputEditorInfo ?: return
        controller.closePanel()
        val accepted = EditorInfoCompat.getContentMimeTypes(info).any { ClipDescription.compareMimeTypes("image/gif", it) }
        if (!accepted) {
            Toast.makeText(this, R.string.gif_unsupported, Toast.LENGTH_SHORT).show()
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.gifs", file)
        val content = InputContentInfoCompat(uri, ClipDescription("GIF", arrayOf("image/gif")), null)
        InputConnectionCompat.commitContent(
            ic,
            info,
            content,
            InputConnectionCompat.INPUT_CONTENT_GRANT_READ_URI_PERMISSION,
            null,
        )
    }

    /** Emoji history is personal data: never recorded or shown in private fields (REQ-017). */
    private fun recordEmoji(emoji: String) {
        if (controller.policy.learning) personal.recordEmoji(emoji)
    }

    private fun visibleRecents(recents: List<String>): List<String> = if (controller.policy.learning) recents else emptyList()

    // ---- clipboard (REQ-063/064) ----

    /**
     * Listener path: the system calls this in our process when any app copies. The default IME may
     * read the clipboard on Android 10+ (other background apps may not), so this normally works.
     * A copy made in a private field or with history off is marked seen without reading it, so the
     * catch-up never saves it. Reading while the keyboard is hidden is unchanged (owner decision).
     */
    private fun captureClip() {
        val cm = clipboardManager ?: return
        // Until the real setting has loaded from disk: do not read and do not mark seen.
        val st = settingsStore.clipboardState.value ?: return
        val ts = currentClipTimestamp(cm)
        // Never read while a password or other private field is focused (REQ-017, D-034 Q7).
        val action =
            ClipCapture.listenerAction(
                clipboardEnabled = st.enabled,
                keyboardShown = isInputViewShown,
                fieldAllowsCapture = controller.policy.clipboardCapture,
            )
        when (action) {
            ClipAction.IGNORE -> Unit
            ClipAction.MARK_SEEN -> markClipSeen(ts, clipKey(cm))
            ClipAction.READ -> readAndStoreClip(cm, ts)
        }
    }

    /**
     * Catch-up path, run when the keyboard or the clipboard panel opens. It saves a copy the
     * listener missed (keyboard process not running at copy time, or a listener the OEM suppressed).
     * The description carries the timestamp without the content, so the content is read at most
     * once per new clip, not on every field focus.
     */
    private fun catchUpClip() {
        val cm = clipboardManager ?: return
        val st = settingsStore.clipboardState.value ?: return
        val ts = currentClipTimestamp(cm)
        val key = clipKey(cm)
        val action =
            ClipCapture.catchUpAction(
                clipboardEnabled = st.enabled,
                fieldAllowsCapture = controller.policy.clipboardCapture,
                timestampMs = ts,
                clipKey = key,
                lastSeenTimestampMs = lastSeenClipTs,
                lastUnknownKey = lastUnknownClipKey,
                enabledSinceMs = st.enabledSinceMs,
                nowMs = System.currentTimeMillis(),
            )
        when (action) {
            ClipAction.IGNORE -> Unit
            ClipAction.MARK_SEEN -> markClipSeen(ts, key)
            ClipAction.READ -> readAndStoreClip(cm, ts)
        }
    }

    /** Marks the current clip seen from its description only; the content is never read. */
    private fun markCurrentClipSeen() {
        val cm = clipboardManager ?: return
        if (settingsStore.clipboardState.value == null) return
        markClipSeen(currentClipTimestamp(cm), clipKey(cm))
    }

    private fun clipPrefs() = getSharedPreferences(CLIP_PREFS, MODE_PRIVATE)

    private fun currentClipTimestamp(cm: ClipboardManager): Long? = runCatching { cm.primaryClipDescription?.timestamp }.getOrNull()

    /** Identifies a clip without a timestamp by a hash of its description, never its text. */
    private fun clipKey(cm: ClipboardManager): String? =
        runCatching {
            cm.primaryClipDescription?.let { d ->
                ClipCapture.clipKey(d.label, (0 until d.mimeTypeCount).map { d.getMimeType(it) })
            }
        }.getOrNull()

    /**
     * Loads the persisted clip state. On first run it seeds last-seen from the current clip without
     * saving it; a current clip without a timestamp is recorded by its key, so it is not imported.
     */
    private fun loadClipState(cm: ClipboardManager?) {
        val prefs = clipPrefs()
        val stored = if (prefs.contains(KEY_LAST_SEEN_CLIP)) prefs.getLong(KEY_LAST_SEEN_CLIP, ClipCapture.NO_CLIP) else null
        val currentTs = cm?.let(::currentClipTimestamp)
        lastSeenClipTs = ClipCapture.initialLastSeen(stored, currentTs)
        lastUnknownClipKey = prefs.getString(KEY_LAST_UNKNOWN_CLIP, null)
        if (stored == null) {
            val edit = prefs.edit().putLong(KEY_LAST_SEEN_CLIP, lastSeenClipTs)
            ClipCapture.firstRunUnknownKey(currentTs, cm?.let(::clipKey))?.let { key ->
                lastUnknownClipKey = key
                edit.putString(KEY_LAST_UNKNOWN_CLIP, key)
            }
            edit.apply()
        }
    }

    /**
     * Records a clip as judged. A known timestamp is persisted, so a deleted or cleared clip is not
     * saved again after a restart. A clip without a timestamp is recorded by its description key, so
     * each such clip is judged once and a later, different one is still judged. Runs on the main
     * thread (listener and IME callbacks), so the write uses apply(), not a blocking commit().
     */
    private fun markClipSeen(
        ts: Long?,
        key: String?,
    ) {
        if (ts == null) return
        if (!ClipCapture.isKnownTimestamp(ts)) {
            if (key == lastUnknownClipKey) return
            lastUnknownClipKey = key
            clipPrefs().edit().putString(KEY_LAST_UNKNOWN_CLIP, key).apply()
            return
        }
        if (ts == lastSeenClipTs) return
        lastSeenClipTs = ts
        clipPrefs().edit().putLong(KEY_LAST_SEEN_CLIP, ts).apply()
    }

    private fun readAndStoreClip(
        cm: ClipboardManager,
        descriptionTs: Long?,
    ) {
        val key = clipKey(cm)
        val clip = runCatching { cm.primaryClip }.getOrNull()
        if (clip == null) {
            // The platform returns null when it denies access; hasPrimaryClip() is gated the same way
            // on stock Android, so the hint only shows on builds that deny content but admit a clip.
            clipReadBlocked.value = runCatching { cm.hasPrimaryClip() }.getOrDefault(false)
            // Judged once: do not repeat the full read on every focus.
            markClipSeen(descriptionTs, key)
            return
        }
        clipReadBlocked.value = false
        val desc = clip.description
        markClipSeen(desc.timestamp.takeIf { ClipCapture.isKnownTimestamp(it) } ?: descriptionTs, key)
        if (clip.itemCount == 0) return
        val snap =
            ClipSnapshot(
                text = clipText(clip.getItemAt(0)),
                sensitiveExtra = desc.extras?.getBoolean(ClipCapture.EXTRA_IS_SENSITIVE) == true,
                label = desc.label?.toString(),
                timestampMs = desc.timestamp,
            )
        val text = snap.text
        if (ClipCapture.shouldCapture(settingsStore.clipboardState.value?.enabled == true, true, ClipCapture.isSensitive(snap), text)) {
            personal.addClip(text!!, sensitive = false)
        }
    }

    /** Plain text, else the text of a not-too-large HTML clip, else a web link. Content URIs are not opened. */
    private fun clipText(item: ClipData.Item): String? {
        item.text?.let { return it.toString() }
        item.htmlText?.let { html ->
            return if (ClipCapture.htmlWithinCap(html.length)) Html.fromHtml(html, Html.FROM_HTML_MODE_COMPACT).toString().trim() else null
        }
        val uri = item.uri ?: return null
        return uri.toString().takeIf { uri.scheme == "http" || uri.scheme == "https" }
    }

    // ---- ImeHost ----

    override fun showImePicker() {
        (getSystemService(INPUT_METHOD_SERVICE) as InputMethodManager).showInputMethodPicker()
    }

    override fun openPanel(panel: Panel) = Unit

    override fun startVoiceInput() {
        if (!voice.start(controller.state.language)) openApp(MainActivity.SECTION_VOICE)
    }

    override fun openSettings() = openApp(MainActivity.SECTION_SETTINGS)

    override fun keyFeedback(code: Int) {
        keyboard?.let { feedback.onKeyDown(it, code, settings) }
    }

    private fun openApp(section: String) {
        val intent =
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
                .putExtra(MainActivity.EXTRA_SECTION, section)
        startActivity(intent)
        requestHideSelf(0)
    }

    // ---- KeyActionListener ----

    override fun onKeyDown(code: Int) = keyFeedback(code)

    override fun onKey(
        code: Int,
        neighbours: String,
    ) = controller.onKey(code, neighbours)

    override fun onText(text: String) = controller.onText(text)

    override fun onShiftDown() = controller.onShiftDown()

    override fun onShiftUp() = controller.onShiftUp()

    override fun onShiftHeld() = controller.onShiftHeld()

    override fun onSpaceSlide(steps: Int) = controller.onSpaceSlide(steps)

    override fun onDeleteWords(words: Int) = controller.onDeleteWords(words)

    override fun onSwipe(trace: SwipeTrace) = controller.onSwipe(trace)

    // ---- StripListener ----

    override fun onSuggestion(item: StripItem) {
        keyFeedback(0)
        controller.onSuggestionPicked(item)
    }

    override fun onToolbar(action: ToolbarAction) {
        keyFeedback(0)
        when (action) {
            ToolbarAction.CHOOSER -> controller.openPanel(Panel.CHOOSER)
            ToolbarAction.EMOJI -> controller.openPanel(Panel.EMOJI)
            ToolbarAction.CLIPBOARD -> {
                catchUpClip()
                controller.openPanel(Panel.CLIPBOARD)
            }
            ToolbarAction.SETTINGS -> openSettings()
            ToolbarAction.MIC -> startVoiceInput()
        }
    }

    private object UptimeClock : Clock {
        override fun nowMs(): Long = SystemClock.uptimeMillis()
    }

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val CLIP_PREFS = "clipboard_state"
        const val KEY_LAST_SEEN_CLIP = "last_seen_clip_ts"
        const val KEY_LAST_UNKNOWN_CLIP = "last_unknown_clip_key"
    }
}
