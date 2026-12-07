package app.hohe.keyboard.core.clipboard

import java.security.MessageDigest

/**
 * What the keyboard read from the system clipboard, stripped of Android types so the capture
 * rules can be unit tested (REQ-063/064, REQ-017).
 *
 * @property text the first item as text, or null when the clip has no text form.
 * @property sensitiveExtra the `android.content.extra.IS_SENSITIVE` flag from the clip description.
 * @property label the clip description label, used only for a password-manager heuristic.
 * @property timestampMs when the clip was copied, in `System.currentTimeMillis()` time; 0 or less
 *   means unknown.
 */
data class ClipSnapshot(
    val text: String?,
    val sensitiveExtra: Boolean,
    val label: String?,
    val timestampMs: Long,
)

/** What the listener or the catch-up read does with the current system clip. */
enum class ClipAction {
    /** Nothing to do: no clip, or this clip was already judged. */
    IGNORE,

    /** Do not read the clip; record it as seen so it is never saved later. */
    MARK_SEEN,

    /** Read the clip and save it if [ClipCapture.shouldCapture] allows. */
    READ,
}

/** Pure clipboard-capture rules shared by the clipboard listener and the catch-up read. */
object ClipCapture {
    /**
     * `ClipDescription.EXTRA_IS_SENSITIVE` is public API only from Android 13, but the key string
     * is what password managers set on every version, so it is read on older versions too.
     */
    const val EXTRA_IS_SENSITIVE: String = "android.content.extra.IS_SENSITIVE"

    /** Same as the store's limit; longer clips are not kept. */
    const val MAX_CLIP_CHARS: Int = 10_000

    /** HTML-only clips larger than this are skipped before parsing (markup is bulkier than text). */
    const val MAX_HTML_CHARS: Int = 5 * MAX_CLIP_CHARS

    /** A catch-up read ignores clips older than the 24 h life of an unpinned item. */
    const val CATCH_UP_MAX_AGE_MS: Long = 24L * 60 * 60 * 1000

    /** Stored last-seen value meaning "no clip judged yet" (first run seeded with no clip). */
    const val NO_CLIP: Long = Long.MIN_VALUE

    private val SENSITIVE_LABEL =
        Regex("\\b(password|passcode|passwd|otp|one-time code|pin code)\\b", RegexOption.IGNORE_CASE)

    /** True for a usable copy timestamp; 0 or negative means the platform did not give one. */
    fun isKnownTimestamp(timestampMs: Long?): Boolean = timestampMs != null && timestampMs > 0L

    /**
     * True when the clip may go into clipboard history.
     *
     * @param fieldAllowsCapture false while the keyboard is shown in a field whose policy forbids
     *   capture (password, incognito, numeric, address; D-034 Q7).
     */
    fun shouldCapture(
        clipboardEnabled: Boolean,
        fieldAllowsCapture: Boolean,
        isSensitive: Boolean,
        text: String?,
    ): Boolean =
        clipboardEnabled &&
            fieldAllowsCapture &&
            !isSensitive &&
            text != null &&
            text.isNotBlank() &&
            text.length <= MAX_CLIP_CHARS

    /** True when an HTML-only clip is small enough to parse. */
    fun htmlWithinCap(htmlLength: Int): Boolean = htmlLength <= MAX_HTML_CHARS

    /** Sensitive when the extra is set or the label names a secret as a whole word. */
    fun isSensitive(clip: ClipSnapshot): Boolean {
        if (clip.sensitiveExtra) return true
        val label = clip.label ?: return false
        return SENSITIVE_LABEL.containsMatchIn(label)
    }

    /**
     * Decides the listener path (a copy just happened). With history off, or while the keyboard is
     * shown in a field that forbids capture, the clip is marked seen without reading it (REQ-017).
     * Reading while the keyboard is hidden is unchanged pending an owner decision.
     */
    fun listenerAction(
        clipboardEnabled: Boolean,
        keyboardShown: Boolean,
        fieldAllowsCapture: Boolean,
    ): ClipAction = if (!clipboardEnabled || (keyboardShown && !fieldAllowsCapture)) ClipAction.MARK_SEEN else ClipAction.READ

    /**
     * Decides the catch-up read, run when the keyboard or the clipboard panel opens.
     *
     * A clip met while history is off, or while a private field is focused, is marked seen, so
     * turning history on or moving to a normal field never saves it afterwards. A clip copied
     * before history was last turned on ([enabledSinceMs]) is marked seen too: it was copied while
     * history was off, even if the keyboard process was not running then.
     *
     * Clips without a timestamp are told apart by a description key ([clipKey], no text read);
     * one already judged ([lastUnknownKey]) is ignored. Two different unknown-timestamp clips with
     * the same key cannot be told apart (documented limit). This only arises on OEM builds that
     * omit the clip timestamp; AOSP sets it on every copy from API 26.
     *
     * @param timestampMs the current clip's timestamp from its description, or null when there is no
     *   clip or the platform denied the description.
     */
    fun catchUpAction(
        clipboardEnabled: Boolean,
        fieldAllowsCapture: Boolean,
        timestampMs: Long?,
        clipKey: String?,
        lastSeenTimestampMs: Long,
        lastUnknownKey: String?,
        enabledSinceMs: Long,
        nowMs: Long,
    ): ClipAction {
        if (timestampMs == null) return ClipAction.IGNORE
        if (!isKnownTimestamp(timestampMs)) {
            if (clipKey == lastUnknownKey) return ClipAction.IGNORE
        } else {
            if (timestampMs == lastSeenTimestampMs) return ClipAction.IGNORE
            if (nowMs - timestampMs > CATCH_UP_MAX_AGE_MS) return ClipAction.MARK_SEEN
            if (timestampMs < enabledSinceMs) return ClipAction.MARK_SEEN
        }
        if (!clipboardEnabled || !fieldAllowsCapture) return ClipAction.MARK_SEEN
        return ClipAction.READ
    }

    /** True when history went from off to on; the current clip is then marked seen. */
    fun historyTurnedOn(
        previous: Boolean?,
        current: Boolean,
    ): Boolean = previous == false && current

    /**
     * Last-seen value at process start. On first run ([stored] is null) it is seeded from the
     * current clip without saving it, so installing or updating never imports an old copy.
     */
    fun initialLastSeen(
        stored: Long?,
        currentTimestampMs: Long?,
    ): Long = stored ?: currentTimestampMs?.takeIf { isKnownTimestamp(it) } ?: NO_CLIP

    /**
     * On first run, a current clip without a timestamp is recorded as judged by its key, so it is
     * not imported either. Returns null when the timestamp is known (the timestamp seeds instead).
     */
    fun firstRunUnknownKey(
        currentTimestampMs: Long?,
        currentKey: String?,
    ): String? = if (currentTimestampMs != null && !isKnownTimestamp(currentTimestampMs)) currentKey else null

    /**
     * Key for a clip without a timestamp: SHA-256 (hex) of `label|mimes`. Hashed because some apps
     * put the copied text in the label, and the key is persisted.
     */
    fun clipKey(
        label: CharSequence?,
        mimeTypes: List<String>,
    ): String {
        val raw = "$label|${mimeTypes.joinToString(",")}"
        val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
