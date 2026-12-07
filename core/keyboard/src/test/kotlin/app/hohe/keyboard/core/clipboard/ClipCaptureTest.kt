package app.hohe.keyboard.core.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ClipCaptureTest {
    private fun snap(
        text: String? = "hello",
        sensitive: Boolean = false,
        label: String? = null,
        ts: Long = 1_000L,
    ) = ClipSnapshot(text, sensitive, label, ts)

    @Test
    fun extraKeyMatchesPlatformConstant() {
        // ClipDescription.EXTRA_IS_SENSITIVE (API 33) has this value; older password managers use it too.
        assertEquals("android.content.extra.IS_SENSITIVE", ClipCapture.EXTRA_IS_SENSITIVE)
    }

    @Test
    fun capturesPlainTextWhenEnabledAndFieldAllows() {
        assertTrue(ClipCapture.shouldCapture(true, true, false, "hello"))
    }

    @Test
    fun historyOffNeverCaptures() {
        assertFalse(ClipCapture.shouldCapture(false, true, false, "hello"))
    }

    @Test
    fun privateFieldNeverCaptures() {
        assertFalse(ClipCapture.shouldCapture(true, false, false, "hello"))
    }

    @Test
    fun sensitiveClipNeverCaptures() {
        assertFalse(ClipCapture.shouldCapture(true, true, true, "hunter2"))
    }

    @Test
    fun nullBlankAndOversizedTextAreSkipped() {
        assertFalse(ClipCapture.shouldCapture(true, true, false, null))
        assertFalse(ClipCapture.shouldCapture(true, true, false, "  \n "))
        assertFalse(ClipCapture.shouldCapture(true, true, false, "x".repeat(ClipCapture.MAX_CLIP_CHARS + 1)))
        assertTrue(ClipCapture.shouldCapture(true, true, false, "x".repeat(ClipCapture.MAX_CLIP_CHARS)))
    }

    @Test
    fun sensitiveFromExtraOrPasswordManagerLabel() {
        assertTrue(ClipCapture.isSensitive(snap(sensitive = true)))
        assertTrue(ClipCapture.isSensitive(snap(label = "Password")))
        assertTrue(ClipCapture.isSensitive(snap(label = "OTP code")))
        assertFalse(ClipCapture.isSensitive(snap(label = "Copied text")))
        assertFalse(ClipCapture.isSensitive(snap(label = null)))
    }

    @Test
    fun catchUpSkipsAlreadySeenClip() {
        assertFalse(ClipCapture.isUnseen(snap(ts = 5_000L), lastSeenTimestampMs = 5_000L, nowMs = 6_000L))
        assertTrue(ClipCapture.isUnseen(snap(ts = 5_000L), lastSeenTimestampMs = 4_000L, nowMs = 6_000L))
    }

    @Test
    fun catchUpSkipsClipsOlderThan24Hours() {
        val now = ClipCapture.CATCH_UP_MAX_AGE_MS + 10_000L
        assertFalse(ClipCapture.isUnseen(snap(ts = 9_000L), lastSeenTimestampMs = Long.MIN_VALUE, nowMs = now))
        assertTrue(ClipCapture.isUnseen(snap(ts = 10_000L), lastSeenTimestampMs = Long.MIN_VALUE, nowMs = now))
    }
}
