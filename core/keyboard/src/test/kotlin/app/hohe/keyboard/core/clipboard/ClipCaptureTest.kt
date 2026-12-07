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

    private fun action(
        enabled: Boolean = true,
        field: Boolean = true,
        ts: Long? = 5_000L,
        lastSeen: Long = ClipCapture.NO_CLIP,
        unknownJudged: Boolean = false,
        now: Long = 6_000L,
    ) = ClipCapture.catchUpAction(enabled, field, ts, lastSeen, unknownJudged, now)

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
    fun hugeHtmlIsSkippedBeforeParsing() {
        assertTrue(ClipCapture.htmlWithinCap(ClipCapture.MAX_HTML_CHARS))
        assertFalse(ClipCapture.htmlWithinCap(ClipCapture.MAX_HTML_CHARS + 1))
    }

    @Test
    fun sensitiveFromExtraOrPasswordManagerLabel() {
        assertTrue(ClipCapture.isSensitive(snap(sensitive = true)))
        assertTrue(ClipCapture.isSensitive(snap(label = "Password")))
        assertTrue(ClipCapture.isSensitive(snap(label = "OTP code")))
        assertTrue(ClipCapture.isSensitive(snap(label = "Your PIN code")))
        assertFalse(ClipCapture.isSensitive(snap(label = "Copied text")))
        assertFalse(ClipCapture.isSensitive(snap(label = null)))
    }

    @Test
    fun labelMatchIsWholeWordOnly() {
        assertFalse(ClipCapture.isSensitive(snap(label = "Footprint")))
        assertFalse(ClipCapture.isSensitive(snap(label = "Hotpot recipe")))
        assertFalse(ClipCapture.isSensitive(snap(label = "Spin codes")))
    }

    @Test
    fun catchUpReadsANewFreshClip() {
        assertEquals(CatchUpAction.READ, action())
    }

    @Test
    fun catchUpIgnoresAlreadySeenClipOrMissingClip() {
        assertEquals(CatchUpAction.IGNORE, action(lastSeen = 5_000L))
        assertEquals(CatchUpAction.IGNORE, action(ts = null))
    }

    @Test
    fun catchUpInPrivateFieldMarksSeenWithoutReading() {
        assertEquals(CatchUpAction.MARK_SEEN, action(field = false))
    }

    @Test
    fun catchUpWithHistoryOffMarksSeenWithoutReading() {
        assertEquals(CatchUpAction.MARK_SEEN, action(enabled = false))
    }

    @Test
    fun turningHistoryOnLaterDoesNotSaveTheEarlierClip() {
        // History off: the clip is marked seen (the caller stores its timestamp as last-seen).
        val first = action(enabled = false, ts = 5_000L)
        assertEquals(CatchUpAction.MARK_SEEN, first)
        val lastSeen = 5_000L
        // History turned on, same clip still on the clipboard: nothing is read or saved.
        assertEquals(CatchUpAction.IGNORE, action(enabled = true, ts = 5_000L, lastSeen = lastSeen))
        // A new copy after that is saved as usual.
        assertEquals(CatchUpAction.READ, action(enabled = true, ts = 5_500L, lastSeen = lastSeen))
    }

    @Test
    fun catchUpMarksClipsOlderThan24HoursSeen() {
        val now = ClipCapture.CATCH_UP_MAX_AGE_MS + 10_000L
        assertEquals(CatchUpAction.MARK_SEEN, action(ts = 9_000L, now = now))
        assertEquals(CatchUpAction.READ, action(ts = 10_000L, now = now))
    }

    @Test
    fun unknownTimestampIsJudgedOncePerProcess() {
        assertEquals(CatchUpAction.READ, action(ts = 0L))
        assertEquals(CatchUpAction.MARK_SEEN, action(ts = 0L, enabled = false))
        assertEquals(CatchUpAction.IGNORE, action(ts = 0L, unknownJudged = true))
        assertFalse(ClipCapture.isKnownTimestamp(0L))
        assertFalse(ClipCapture.isKnownTimestamp(null))
    }

    @Test
    fun firstRunSeedsLastSeenFromCurrentClipWithoutSaving() {
        assertEquals(7_000L, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = 7_000L))
        assertEquals(ClipCapture.NO_CLIP, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = null))
        assertEquals(ClipCapture.NO_CLIP, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = 0L))
        // A stored value from an earlier process wins, so a deleted clip is not saved again.
        assertEquals(3_000L, ClipCapture.initialLastSeen(stored = 3_000L, currentTimestampMs = 7_000L))
        assertEquals(
            CatchUpAction.IGNORE,
            action(ts = 3_000L, lastSeen = ClipCapture.initialLastSeen(3_000L, 3_000L), now = 4_000L),
        )
    }
}
