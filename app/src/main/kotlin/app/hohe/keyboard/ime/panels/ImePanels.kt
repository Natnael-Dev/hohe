package app.hohe.keyboard.ime.panels

import android.graphics.Paint
import android.icu.text.DisplayContext
import android.icu.text.NumberFormat
import android.icu.text.RelativeDateTimeFormatter
import android.icu.util.ULocale
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.hohe.keyboard.MainActivity
import app.hohe.keyboard.R
import app.hohe.keyboard.core.ime.Panel
import app.hohe.keyboard.core.settings.KeyboardSettings
import app.hohe.keyboard.core.settings.TypingLanguage
import app.hohe.keyboard.core.theme.KeyboardTheme
import app.hohe.keyboard.data.ClipItem
import app.hohe.keyboard.data.PersonalDataStore
import app.hohe.keyboard.english.emoji.EmojiEntry
import app.hohe.keyboard.english.emoji.EmojiSearch
import app.hohe.keyboard.ime.EngineHost
import app.hohe.keyboard.ime.Icon
import app.hohe.keyboard.ime.Icons
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

class PanelCallbacks(
    val onText: (String, Boolean) -> Unit,
    val onDelete: () -> Unit,
    val onSpace: () -> Unit,
    val onClose: () -> Unit,
    val onLanguage: (TypingLanguage) -> Unit,
    val onVoice: () -> Unit,
    val onOpenApp: (String) -> Unit,
    val onClipboardEnabled: (Boolean) -> Unit,
    /** A GIF saved under the app cache, ready to share with the text field. */
    val onGif: (File) -> Unit,
)

private fun Int.c() = Color(this)

/** Non-key surfaces drawn in place of the keys, at the same height (keyboard-engine-architecture §8). */
@Composable
fun ImePanels(
    panel: Panel,
    theme: KeyboardTheme,
    language: TypingLanguage,
    personal: PersonalDataStore,
    engines: EngineHost,
    settingsFlow: StateFlow<KeyboardSettings>,
    clipReadBlocked: StateFlow<Boolean>,
    voiceAvailable: Boolean,
    cb: PanelCallbacks,
) {
    // Observed, not snapshotted: the clipboard switch must reflect a change made from the panel.
    val settings by settingsFlow.collectAsState()
    val readBlocked by clipReadBlocked.collectAsState()
    Box(Modifier.fillMaxSize().background(theme.background.c())) {
        when (panel) {
            Panel.EMOJI -> EmojiPanel(theme, personal, engines, cb)
            Panel.CLIPBOARD -> ClipboardPanel(theme, language, personal, settings.clipboardEnabled, readBlocked, cb)
            Panel.CHOOSER -> ChooserPanel(theme, language, settings.handwritingOptIn, voiceAvailable, cb)
            Panel.NONE -> Unit
        }
    }
}

@Composable
private fun PanelFooter(
    theme: KeyboardTheme,
    cb: PanelCallbacks,
    showSpace: Boolean,
) {
    Row(
        Modifier.fillMaxWidth().height(56.dp).padding(horizontal = 4.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        FooterKey(stringResource(R.string.key_letters_short), theme, Modifier.width(72.dp), cb.onClose)
        if (showSpace) FooterKey(" ", theme, Modifier.weight(1f), cb.onSpace, isLetter = true) else Box(Modifier.weight(1f))
        FooterKey("⌫", theme, Modifier.width(72.dp), cb.onDelete, description = stringResource(R.string.key_delete))
    }
}

@Composable
private fun FooterKey(
    label: String,
    theme: KeyboardTheme,
    modifier: Modifier,
    onClick: () -> Unit,
    isLetter: Boolean = false,
    description: String? = null,
) {
    Box(
        modifier
            .height(48.dp)
            .background((if (isLetter) theme.key else theme.fnKey).c(), RoundedCornerShape(6.dp))
            .clickable(onClick = onClick)
            .semantics { if (description != null) contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = theme.fnText.c(), fontSize = 16.sp, fontWeight = FontWeight.Medium)
    }
}

// ---- Emoji (REQ-060) ----

@Composable
private fun EmojiPanel(
    theme: KeyboardTheme,
    personal: PersonalDataStore,
    engines: EngineHost,
    cb: PanelCallbacks,
) {
    val recents by personal.emojiRecents.collectAsState()
    // Loaded off the UI thread: the first open parses the bundled emoji data.
    val data by produceState<EmojiPanelData?>(null, engines) {
        value =
            withContext(Dispatchers.Default) {
                EmojiPanelData(engines.emojiCategories(), engines.emojiEntries())
            }
    }
    val names = remember(data) { data?.entries.orEmpty().associate { it.emoji to it.nameEn } }
    var query by remember { mutableStateOf("") }
    val searchTab = EmojiCategory(SEARCH_TAB, "🔍", emptyList())
    // The GIF tab goes last so the search, recents and category indices below stay as they are.
    val tabs =
        listOf(searchTab, EmojiCategory("recent", "🕘", recents)) +
            data?.categories.orEmpty() +
            EmojiCategory(GIF_TAB, "GIF", emptyList())
    // Index 0 is search, 1 is recents, categories start at 2. Open on recents when there are some.
    var selected by remember { mutableIntStateOf(if (recents.isEmpty()) 2 else 1) }
    val onSearch = tabs.getOrNull(selected)?.id == SEARCH_TAB
    val onGif = tabs.getOrNull(selected)?.id == GIF_TAB
    Column(Modifier.fillMaxSize()) {
        LazyRow(Modifier.fillMaxWidth().height(48.dp)) {
            itemsIndexed(tabs) { i, cat ->
                Box(
                    Modifier
                        .size(48.dp, 48.dp)
                        .clickable { selected = i }
                        .semantics { contentDescription = cat.id },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(cat.icon, fontSize = 20.sp)
                    if (i == selected) {
                        Box(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .width(28.dp)
                                .height(3.dp)
                                .background(theme.accent.c(), RoundedCornerShape(2.dp)),
                        )
                    }
                }
            }
        }
        if (onGif) {
            Box(Modifier.weight(1f).fillMaxWidth()) { GifTab(theme, cb) }
        } else if (onSearch) {
            Text(
                if (query.isEmpty()) stringResource(R.string.emoji_search_hint) else query,
                color = theme.text.c(),
                fontSize = 15.sp,
                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
            )
            EmojiSearchKeys(theme) { key ->
                query =
                    when (key) {
                        "⌫" -> query.dropLast(1)
                        "␣" -> if (query.isEmpty() || query.endsWith(" ")) query else "$query "
                        else -> query + key
                    }
            }
        }
        val list =
            if (onSearch) {
                if (query.isBlank()) emptyList() else EmojiSearch.search(data?.entries.orEmpty(), query)
            } else {
                tabs.getOrNull(selected)?.emojis.orEmpty()
            }
        val emptyText =
            when {
                data == null -> null
                onSearch && query.isNotBlank() -> R.string.emoji_no_results
                onSearch -> R.string.emoji_search_hint
                else -> R.string.emoji_no_recents
            }
        if (onGif) {
            // The GIF tab drew itself above.
        } else if (list.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                if (emptyText != null) {
                    Text(stringResource(emptyText), color = theme.hint.c(), fontSize = 14.sp)
                }
            }
        } else {
            LazyVerticalGrid(GridCells.Fixed(8), Modifier.weight(1f).fillMaxWidth()) {
                items(list) { e ->
                    Box(
                        Modifier
                            .height(48.dp)
                            .clickable { cb.onText(e, true) }
                            .semantics { contentDescription = names[e] ?: e },
                        contentAlignment = Alignment.Center,
                    ) { Text(e, fontSize = 24.sp) }
                }
            }
        }
        PanelFooter(theme, cb, showSpace = true)
    }
}

private const val SEARCH_TAB = "search"
private const val GIF_TAB = "gif"

private class EmojiPanelData(
    val categories: List<EmojiCategory>,
    val entries: List<EmojiEntry>,
)

/** Letter keys for the emoji search, typed in-panel because the app field never gets our keys. */
@Composable
internal fun EmojiSearchKeys(
    theme: KeyboardTheme,
    onKey: (String) -> Unit,
) {
    val keys = ('a'..'z').map { it.toString() } + listOf("⌫", "␣")
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        keys.chunked(7).forEach { row ->
            Row(
                Modifier.fillMaxWidth().height(32.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                row.forEach { k ->
                    val label =
                        when (k) {
                            "⌫" -> stringResource(R.string.key_delete)
                            "␣" -> stringResource(R.string.emoji_search_space)
                            else -> k
                        }
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxHeight()
                            .background(theme.key.c(), RoundedCornerShape(6.dp))
                            .clickable { onKey(k) }
                            .semantics { contentDescription = label },
                        contentAlignment = Alignment.Center,
                    ) { Text(k, color = theme.text.c(), fontSize = 15.sp) }
                }
                repeat(7 - row.size) { Box(Modifier.weight(1f)) }
            }
        }
    }
}

data class EmojiCategory(
    val id: String,
    val icon: String,
    val emojis: List<String>,
)

// ---- Clipboard (REQ-063/064) ----

@Composable
private fun ClipboardPanel(
    theme: KeyboardTheme,
    language: TypingLanguage,
    personal: PersonalDataStore,
    enabled: Boolean,
    readBlocked: Boolean,
    cb: PanelCallbacks,
) {
    val clips by personal.clipboard.collectAsState()
    val scope = rememberCoroutineScope()
    // Times read in the keyboard language, not the phone's, to match what the user is typing.
    val timeFormatter = remember(language) { clipTimeFormatter(language) }
    // Wall clock, like the store's created_at; refreshed so "2 min ago" stays true while open.
    val now by produceState(System.currentTimeMillis()) {
        while (true) {
            delay(CLIP_TIME_REFRESH_MS)
            value = System.currentTimeMillis()
        }
    }
    val unpinned = clips.count { !it.pinned }
    var confirmClear by remember { mutableStateOf(false) }
    if (unpinned == 0 || !enabled) confirmClear = false
    Column(Modifier.fillMaxSize()) {
        if (confirmClear) {
            ClipClearConfirm(theme, unpinned, onCancel = { confirmClear = false }) {
                confirmClear = false
                scope.launch { personal.clearUnpinnedClips() }
            }
        } else {
            ClipHeader(theme, enabled, showClear = enabled && unpinned > 0, onClear = { confirmClear = true }, cb)
        }
        if (enabled && readBlocked) {
            Text(
                stringResource(R.string.clipboard_blocked),
                color = theme.text.c(),
                fontSize = 12.sp,
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                        .background(theme.fnKey.c(), RoundedCornerShape(8.dp))
                        .padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
        when {
            !enabled -> ClipEmptyState(theme, R.string.clipboard_off, R.string.clipboard_off_detail, Modifier.weight(1f))
            clips.isEmpty() -> ClipEmptyState(theme, R.string.clipboard_empty, R.string.clipboard_empty_private, Modifier.weight(1f))
            else ->
                LazyVerticalGrid(
                    GridCells.Adaptive(CLIP_CARD_MIN_WIDTH),
                    Modifier.weight(1f).fillMaxWidth().padding(horizontal = 5.dp),
                ) {
                    items(clips, key = { it.id }) { clip ->
                        ClipCard(
                            clip,
                            theme,
                            now,
                            timeFormatter,
                            onPaste = { cb.onText(clip.text, false) },
                            onPin = { scope.launch { personal.setPinned(clip.id, !clip.pinned) } },
                            onDelete = { scope.launch { personal.deleteClip(clip.id) } },
                        )
                    }
                }
        }
        PanelFooter(theme, cb, showSpace = false)
    }
}

@Composable
private fun ClipHeader(
    theme: KeyboardTheme,
    enabled: Boolean,
    showClear: Boolean,
    onClear: () -> Unit,
    cb: PanelCallbacks,
) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.clipboard_title),
            color = theme.text.c(),
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f),
        )
        if (showClear) {
            ClipTextButton(
                stringResource(R.string.clipboard_clear),
                stringResource(R.string.clipboard_clear_desc),
                theme.text,
                null,
                onClear,
            )
        }
        val switchLabel = stringResource(R.string.clipboard_history_switch)
        Box(Modifier.size(64.dp, 48.dp), contentAlignment = Alignment.Center) {
            Switch(
                checked = enabled,
                onCheckedChange = cb.onClipboardEnabled,
                colors =
                    SwitchDefaults.colors(
                        checkedTrackColor = theme.enter.c(),
                        checkedThumbColor = theme.enterText.c(),
                    ),
                modifier = Modifier.semantics { contentDescription = switchLabel },
            )
        }
    }
}

/** Inline confirmation: a dialog cannot be shown from the keyboard window. */
@Composable
private fun ClipClearConfirm(
    theme: KeyboardTheme,
    count: Int,
    onCancel: () -> Unit,
    onConfirm: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().height(48.dp).padding(start = 12.dp, end = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Text(
            pluralStringResource(R.plurals.clipboard_clear_confirm, count, count),
            color = theme.text.c(),
            fontSize = 13.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        val cancel = stringResource(R.string.clipboard_cancel)
        ClipTextButton(cancel, cancel, theme.text, null, onCancel)
        val clear = stringResource(R.string.clipboard_clear)
        ClipTextButton(clear, stringResource(R.string.clipboard_clear_desc), theme.enterText, theme.enter, onConfirm)
    }
}

@Composable
private fun ClipTextButton(
    label: String,
    description: String,
    textColor: Int,
    background: Int?,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .height(48.dp)
            .widthIn(min = 48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description }
            .padding(vertical = 6.dp)
            .then(if (background != null) Modifier.background(background.c(), RoundedCornerShape(8.dp)) else Modifier)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = textColor.c(), fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun ClipEmptyState(
    theme: KeyboardTheme,
    title: Int,
    detail: Int,
    modifier: Modifier,
) {
    Column(
        modifier.fillMaxWidth().padding(horizontal = 24.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(stringResource(title), color = theme.text.c(), fontSize = 14.sp)
        Text(
            stringResource(detail),
            color = theme.hint.c(),
            fontSize = 13.sp,
            modifier = Modifier.padding(top = 6.dp),
        )
    }
}

@Composable
private fun ClipCard(
    clip: ClipItem,
    theme: KeyboardTheme,
    now: Long,
    timeFormatter: RelativeDateTimeFormatter,
    onPaste: () -> Unit,
    onPin: () -> Unit,
    onDelete: () -> Unit,
) {
    val shape = RoundedCornerShape(10.dp)
    val preview = remember(clip.text) { clip.text.replace(WHITESPACE, " ").trim() }
    val pasteLabel = stringResource(R.string.clipboard_paste, preview.take(CLIP_SPOKEN_CHARS))
    Column(
        Modifier
            .padding(3.dp)
            .fillMaxWidth()
            .background(theme.key.c(), shape)
            .then(if (clip.pinned) Modifier.border(1.5.dp, theme.accent.c(), shape) else Modifier),
    ) {
        Text(
            preview,
            color = theme.text.c(),
            fontSize = 14.sp,
            lineHeight = 18.sp,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(min = 48.dp)
                    .clickable(role = Role.Button, onClick = onPaste)
                    .semantics { contentDescription = pasteLabel }
                    .padding(start = 10.dp, end = 10.dp, top = 8.dp, bottom = 4.dp),
        )
        Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                if (clip.pinned) stringResource(R.string.clipboard_pinned) else relativeTime(timeFormatter, clip.createdAtMs, now),
                color = (if (clip.pinned) theme.accent else theme.hint).c(),
                fontSize = 12.sp,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f).padding(start = 10.dp),
            )
            ClipIconAction(
                Icon.PIN,
                if (clip.pinned) theme.accent else theme.hint,
                stringResource(if (clip.pinned) R.string.clipboard_unpin else R.string.clipboard_pin),
                onPin,
            )
            ClipIconAction(Icon.CLOSE, theme.hint, stringResource(R.string.clipboard_delete), onDelete)
        }
    }
}

private fun clipTimeFormatter(language: TypingLanguage): RelativeDateTimeFormatter {
    val locale = ULocale.forLanguageTag(if (language == TypingLanguage.AMHARIC) "am" else "en")
    return RelativeDateTimeFormatter.getInstance(
        locale,
        NumberFormat.getInstance(locale),
        RelativeDateTimeFormatter.Style.SHORT,
        DisplayContext.CAPITALIZATION_FOR_BEGINNING_OF_SENTENCE,
    )
}

/** "Now", "5 min. ago", "3 hr. ago", "2 days ago", in the formatter's locale. */
private fun relativeTime(
    formatter: RelativeDateTimeFormatter,
    createdAtMs: Long,
    now: Long,
): String {
    val ageMin = ((now - createdAtMs).coerceAtLeast(0L) / 60_000L).toDouble()
    return when {
        ageMin < 1 -> formatter.format(RelativeDateTimeFormatter.Direction.PLAIN, RelativeDateTimeFormatter.AbsoluteUnit.NOW)
        ageMin < 60 -> formatter.format(ageMin, RelativeDateTimeFormatter.Direction.LAST, RelativeDateTimeFormatter.RelativeUnit.MINUTES)
        ageMin < 24 * 60 ->
            formatter.format(
                Math.floor(ageMin / 60),
                RelativeDateTimeFormatter.Direction.LAST,
                RelativeDateTimeFormatter.RelativeUnit.HOURS,
            )
        else ->
            formatter.format(
                Math.floor(ageMin / (24 * 60)),
                RelativeDateTimeFormatter.Direction.LAST,
                RelativeDateTimeFormatter.RelativeUnit.DAYS,
            )
    }
}

/** A 48 dp action drawing the keyboard's own stroked icon, so it matches the toolbar. */
@Composable
private fun ClipIconAction(
    icon: Icon,
    tint: Int,
    description: String,
    onClick: () -> Unit,
) {
    val paint = remember { Paint(Paint.ANTI_ALIAS_FLAG) }
    Box(
        Modifier
            .size(48.dp)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = description },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.size(20.dp)) {
            paint.color = tint
            drawIntoCanvas { Icons.draw(it.nativeCanvas, icon, size.width / 2, size.height / 2, size.minDimension, paint) }
        }
    }
}

private val CLIP_CARD_MIN_WIDTH = 150.dp
private const val CLIP_TIME_REFRESH_MS = 30_000L
private const val CLIP_SPOKEN_CHARS = 80
private val WHITESPACE = Regex("\\s+")

// ---- Typing-style chooser (REQ-052) ----

@Composable
private fun ChooserPanel(
    theme: KeyboardTheme,
    language: TypingLanguage,
    handwritingOptIn: Boolean,
    voiceAvailable: Boolean,
    cb: PanelCallbacks,
) {
    Column(Modifier.fillMaxSize().padding(10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StyleCard(
                "abc ➞ አማርኛ",
                stringResource(R.string.style_amharic_sub),
                language == TypingLanguage.AMHARIC,
                theme,
                Modifier.weight(1f),
            ) { cb.onLanguage(TypingLanguage.AMHARIC) }
            StyleCard(
                "English",
                stringResource(R.string.style_english_sub),
                language == TypingLanguage.ENGLISH,
                theme,
                Modifier.weight(1f),
            ) { cb.onLanguage(TypingLanguage.ENGLISH) }
        }
        Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            StyleCard(
                stringResource(R.string.style_handwriting),
                stringResource(if (handwritingOptIn) R.string.style_handwriting_sub else R.string.handwriting_later_short),
                false,
                theme,
                Modifier.weight(1f),
            ) { cb.onOpenApp(MainActivity.SECTION_HANDWRITING) }
            StyleCard(
                stringResource(R.string.style_voice),
                stringResource(if (voiceAvailable) R.string.style_voice_sub else R.string.voice_unavailable),
                false,
                theme,
                Modifier.weight(1f),
            ) { cb.onVoice() }
        }
        PanelFooter(theme, cb, showSpace = false)
    }
}

@Composable
private fun StyleCard(
    title: String,
    subtitle: String,
    selected: Boolean,
    theme: KeyboardTheme,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    Column(
        modifier
            .fillMaxSize()
            .background(theme.key.c(), RoundedCornerShape(12.dp))
            .then(if (selected) Modifier.border(2.dp, theme.accent.c(), RoundedCornerShape(12.dp)) else Modifier)
            .clickable(onClick = onClick)
            .padding(12.dp),
        verticalArrangement = Arrangement.Center,
    ) {
        Text(
            (if (selected) "✓ " else "") + title,
            color = theme.text.c(),
            fontSize = 16.sp,
            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
        )
        Text(subtitle, color = theme.hint.c(), fontSize = 12.sp, maxLines = 2)
    }
}
