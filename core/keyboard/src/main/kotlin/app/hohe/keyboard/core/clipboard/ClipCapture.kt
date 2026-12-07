package app.hohe.keyboard.core.clipboard

import java.util.Locale

/**
 * What the keyboard read from the system clipboard, stripped of Android types so the capture
 * rules can be unit tested (REQ-063/064, REQ-017).
 *
 * @property text the first item as text, or null when the clip has no text form.
 * @property sensitiveExtra the `android.content.extra.IS_SENSITIVE` flag from the clip description.
 * @property label the clip description label, used only for a password-manager heuristic.
 * @property timestampMs when the clip was copied, in `System.currentTimeMillis()` time.
 */
data class ClipSnapshot(
    val text: String?,
    val sensitiveExtra: Boolean,
    val label: String?,
    val timestampMs: Long,
)

/** Pure clipboard-capture rules shared by the clipboard listener and the catch-up read. */
object ClipCapture {
    /**
     * `ClipDescription.EXTRA_IS_SENSITIVE` is public API only from Android 13, but the key string
     * is what password managers set on every version, so it is read on older versions too.
     */
    const val EXTRA_IS_SENSITIVE: String = "android.content.extra.IS_SENSITIVE"

    /** Same as the store's limit; longer clips are not kept. */
    const val MAX_CLIP_CHARS: Int = 10_000

    /** A catch-up read ignores clips older than the 24 h life of an unpinned item. */
    const val CATCH_UP_MAX_AGE_MS: Long = 24L * 60 * 60 * 1000

    private val SENSITIVE_LABEL_WORDS = listOf("password", "passcode", "passwd", "otp", "one-time code", "pin code")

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

    /** Sensitive when the extra is set or the label looks like a password manager's. */
    fun isSensitive(clip: ClipSnapshot): Boolean {
        if (clip.sensitiveExtra) return true
        val label = clip.label?.lowercase(Locale.ROOT) ?: return false
        return SENSITIVE_LABEL_WORDS.any { label.contains(it) }
    }

    /**
     * True when a catch-up read should consider [clip]: the listener has not handled a clip with this
     * timestamp yet, and it is recent enough to still belong in history.
     */
    fun isUnseen(
        clip: ClipSnapshot,
        lastSeenTimestampMs: Long,
        nowMs: Long,
    ): Boolean =
        clip.timestampMs != lastSeenTimestampMs &&
            (clip.timestampMs <= 0L || nowMs - clip.timestampMs <= CATCH_UP_MAX_AGE_MS)
}
