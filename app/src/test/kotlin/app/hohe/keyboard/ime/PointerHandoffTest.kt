package app.hohe.keyboard.ime

import app.hohe.keyboard.core.layout.KeyCodes
import app.hohe.keyboard.core.layout.KeyStyle
import app.hohe.keyboard.ime.KeyboardView.Companion.chordsWithShift
import app.hohe.keyboard.ime.KeyboardView.Companion.handoffFor
import app.hohe.keyboard.ime.KeyboardView.Mode
import app.hohe.keyboard.ime.KeyboardView.PointerHandoff
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PointerHandoffTest {
    @Test
    fun anyTappedKeyIsCommittedWhenTheNextFingerLands() {
        val firstKeys =
            listOf('a'.code, KeyCodes.SPACE, KeyCodes.DELETE, '.'.code, ','.code, KeyCodes.ENTER, KeyCodes.SYMBOLS, KeyCodes.LANGUAGE)
        for (code in firstKeys) {
            assertEquals("first key $code", PointerHandoff.COMMIT_FIRST, handoffFor(Mode.KEY, code))
        }
    }

    @Test
    fun repeatingDeleteStopsAndTheNewKeyIsTyped() {
        assertEquals(PointerHandoff.COMMIT_FIRST, handoffFor(Mode.REPEAT, KeyCodes.DELETE))
        assertEquals(PointerHandoff.COMMIT_FIRST, handoffFor(Mode.CONSUMED, '.'.code))
    }

    @Test
    fun heldShiftChords() {
        assertEquals(PointerHandoff.CHORD, handoffFor(Mode.KEY, KeyCodes.SHIFT))
    }

    @Test
    fun onlyLettersChordWithHeldShift() {
        assertTrue(chordsWithShift(KeyStyle.LETTER))
        // ?123, language, emoji (FUNCTIONAL), space, enter, delete and shift itself are ignored
        for (style in listOf(KeyStyle.FUNCTIONAL, KeyStyle.SPACE, KeyStyle.ENTER, KeyStyle.DELETE, KeyStyle.SHIFT)) {
            assertFalse("$style must not chord", chordsWithShift(style))
        }
    }

    @Test
    fun gesturesInProgressKeepTheTouch() {
        assertEquals(PointerHandoff.KEEP_FIRST, handoffFor(Mode.MORE_KEYS, 'e'.code))
        assertEquals(PointerHandoff.KEEP_FIRST, handoffFor(Mode.SPACE_SLIDE, KeyCodes.SPACE))
        assertEquals(PointerHandoff.KEEP_FIRST, handoffFor(Mode.DELETE_SWIPE, KeyCodes.DELETE))
    }
}
