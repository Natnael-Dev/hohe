package app.hohe.keyboard.core.clipboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
        key: String? = "k",
        lastSeen: Long = ClipCapture.NO_CLIP,
        lastUnknownKey: String? = null,
        enabledSince: Long = 0L,
        now: Long = 6_000L,
    ) = ClipCapture.catchUpAction(enabled, field, ts, key, lastSeen, lastUnknownKey, enabledSince, now)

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

    // ---- listener ----

    @Test
    fun listenerReadsWhenHistoryOnAndFieldAllows() {
        assertEquals(ClipAction.READ, ClipCapture.listenerAction(true, keyboardShown = true, fieldAllowsCapture = true))
    }

    @Test
    fun listenerMarksSeenInPrivateFieldWhileShown() {
        assertEquals(ClipAction.MARK_SEEN, ClipCapture.listenerAction(true, keyboardShown = true, fieldAllowsCapture = false))
    }

    @Test
    fun listenerMarksSeenWithHistoryOff() {
        assertEquals(ClipAction.MARK_SEEN, ClipCapture.listenerAction(false, keyboardShown = false, fieldAllowsCapture = true))
    }

    @Test
    fun listenerReadsWhileHiddenEvenIfLastFieldWasPrivate() {
        // Unchanged behaviour (pending owner decision): a hidden keyboard does not apply the field rule.
        assertEquals(ClipAction.READ, ClipCapture.listenerAction(true, keyboardShown = false, fieldAllowsCapture = false))
    }

    // ---- catch-up ----

    @Test
    fun catchUpReadsANewFreshClip() {
        assertEquals(ClipAction.READ, action())
    }

    @Test
    fun catchUpIgnoresAlreadySeenClipOrMissingClip() {
        assertEquals(ClipAction.IGNORE, action(lastSeen = 5_000L))
        assertEquals(ClipAction.IGNORE, action(ts = null))
    }

    @Test
    fun catchUpInPrivateFieldMarksSeenWithoutReading() {
        assertEquals(ClipAction.MARK_SEEN, action(field = false))
    }

    @Test
    fun catchUpWithHistoryOffMarksSeenWithoutReading() {
        assertEquals(ClipAction.MARK_SEEN, action(enabled = false))
    }

    @Test
    fun turningHistoryOnLaterDoesNotSaveTheEarlierClip() {
        assertEquals(ClipAction.MARK_SEEN, action(enabled = false, ts = 5_000L))
        val lastSeen = 5_000L
        assertEquals(ClipAction.IGNORE, action(enabled = true, ts = 5_000L, lastSeen = lastSeen))
        assertEquals(ClipAction.READ, action(enabled = true, ts = 5_500L, lastSeen = lastSeen))
    }

    @Test
    fun clipCopiedBeforeHistoryWasTurnedOnIsNeverSavedEvenIfProcessWasDead() {
        // Regression (N-A c): copied at 4 000 while history was off and the keyboard process was dead,
        // so neither listener nor catch-up saw it. History turned on at 5 000. Catch-up at 6 000.
        assertEquals(ClipAction.MARK_SEEN, action(ts = 4_000L, enabledSince = 5_000L, now = 6_000L))
        // A copy made after history was turned on is saved.
        assertEquals(ClipAction.READ, action(ts = 5_200L, enabledSince = 5_000L, now = 6_000L))
    }

    @Test
    fun clipBeforeStoreStampIsMarkedSeenEvenWithHistoryOnNow() {
        // F1: history turned on from the app at 5 000 (store stamp) while the keyboard was not running;
        // the clip was copied at 4 000 while history was off. History is on now: still never saved.
        assertEquals(ClipAction.MARK_SEEN, action(enabled = true, field = true, ts = 4_000L, enabledSince = 5_000L))
        assertEquals(ClipAction.MARK_SEEN, action(enabled = true, ts = 4_999L, enabledSince = 5_000L))
        assertEquals(ClipAction.READ, action(enabled = true, ts = 5_000L, enabledSince = 5_000L))
    }

    @Test
    fun unknownClipKeyIsAHashNotTheLabel() {
        val key = ClipCapture.clipKey("my secret note", listOf("text/plain"))
        assertEquals(64, key.length)
        assertTrue(key.all { it in '0'..'9' || it in 'a'..'f' })
        assertFalse(key.contains("secret"))
        assertEquals(key, ClipCapture.clipKey("my secret note", listOf("text/plain")))
        assertFalse(key == ClipCapture.clipKey("other", listOf("text/plain")))
        assertFalse(key == ClipCapture.clipKey("my secret note", listOf("text/html")))
    }

    @Test
    fun historyTurnedOnOnlyOnOffToOn() {
        assertTrue(ClipCapture.historyTurnedOn(previous = false, current = true))
        assertFalse(ClipCapture.historyTurnedOn(previous = true, current = true))
        assertFalse(ClipCapture.historyTurnedOn(previous = null, current = true))
        assertFalse(ClipCapture.historyTurnedOn(previous = true, current = false))
    }

    @Test
    fun catchUpMarksClipsOlderThanOneHourSeen() {
        assertEquals(60L * 60 * 1000, ClipCapture.CATCH_UP_MAX_AGE_MS)
        val now = ClipCapture.CATCH_UP_MAX_AGE_MS + 10_000L
        assertEquals(ClipAction.MARK_SEEN, action(ts = 9_000L, now = now))
        assertEquals(ClipAction.READ, action(ts = 10_000L, now = now))
    }

    @Test
    fun unknownTimestampIsJudgedOncePerClipNotPerProcess() {
        assertEquals(ClipAction.READ, action(ts = 0L, key = "a"))
        assertEquals(ClipAction.MARK_SEEN, action(ts = 0L, key = "a", enabled = false))
        assertEquals(ClipAction.IGNORE, action(ts = 0L, key = "a", lastUnknownKey = "a"))
        // A different unknown-timestamp clip is still judged.
        assertEquals(ClipAction.READ, action(ts = 0L, key = "b", lastUnknownKey = "a"))
        assertFalse(ClipCapture.isKnownTimestamp(0L))
        assertFalse(ClipCapture.isKnownTimestamp(null))
    }

    @Test
    fun firstRunSeedsLastSeenFromCurrentClipWithoutSaving() {
        assertEquals(7_000L, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = 7_000L))
        assertEquals(ClipCapture.NO_CLIP, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = null))
        assertEquals(ClipCapture.NO_CLIP, ClipCapture.initialLastSeen(stored = null, currentTimestampMs = 0L))
        assertEquals(3_000L, ClipCapture.initialLastSeen(stored = 3_000L, currentTimestampMs = 7_000L))
        assertEquals(
            ClipAction.IGNORE,
            action(ts = 3_000L, lastSeen = ClipCapture.initialLastSeen(3_000L, 3_000L), now = 4_000L),
        )
    }

    @Test
    fun firstRunWithUnknownTimestampDoesNotImportTheClip() {
        val seededKey = ClipCapture.firstRunUnknownKey(currentTimestampMs = 0L, currentKey = "a")
        assertEquals("a", seededKey)
        assertEquals(ClipAction.IGNORE, action(ts = 0L, key = "a", lastUnknownKey = seededKey))
        assertNull(ClipCapture.firstRunUnknownKey(currentTimestampMs = 7_000L, currentKey = "a"))
        assertNull(ClipCapture.firstRunUnknownKey(currentTimestampMs = null, currentKey = null))
    }
}
