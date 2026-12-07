package app.hohe.keyboard.core.layout

import app.hohe.keyboard.core.field.CommaVariant
import app.hohe.keyboard.core.field.FieldPolicy
import app.hohe.keyboard.core.field.LayoutKind
import app.hohe.keyboard.core.settings.KeyboardSettings
import app.hohe.keyboard.core.settings.TypingLanguage

/** Pages the user can switch between inside one field. */
enum class KeyboardPage { LETTERS, SYMBOLS, SYMBOLS_SHIFT, NUMPAD }

/**
 * Builds the layout shown for a field, page, language and settings by applying the
 * transforms in a fixed order: base → number row → hint style → comma variant → Amharic.
 */
object LayoutFactory {
    /** Ethiopic full stop (U+1362): a tap on the full-stop key types it in Amharic mode (owner decision). */
    const val ETHIOPIC_FULL_STOP = "።"

    /** Long-press of the Amharic full-stop key: ። ፣ ፧ ፤ ! ? (D-015, D-019, owner decision). */
    val ETHIOPIC_PERIOD_MORE_KEYS = listOf(ETHIOPIC_FULL_STOP, "፣", "፧", "፤", "!", "?")

    /** Birr is offered first on long-press of `$` (REQ-031). */
    const val BIRR = "ብር"

    fun build(
        page: KeyboardPage,
        policy: FieldPolicy,
        settings: KeyboardSettings,
        language: TypingLanguage,
    ): Layout {
        val base =
            when (policy.layout) {
                LayoutKind.NUMBER -> return Layouts.number()
                LayoutKind.NUMBER_PASSWORD -> return Layouts.numberPassword()
                LayoutKind.PHONE -> return if (page == KeyboardPage.SYMBOLS) Layouts.phoneSymbols() else Layouts.phone()
                LayoutKind.QWERTY -> page
            }
        val layout =
            when (base) {
                KeyboardPage.LETTERS -> letters(policy, settings, language)
                KeyboardPage.SYMBOLS -> if (settings.numberRow) Layouts.symbolsWithNumberRow() else Layouts.symbols()
                KeyboardPage.SYMBOLS_SHIFT ->
                    if (settings.numberRow) Layouts.symbolsShiftWithNumberRow() else Layouts.symbolsShift()
                KeyboardPage.NUMPAD -> Layouts.number(fromTextMode = true)
            }
        return withBirr(layout)
    }

    private fun letters(
        policy: FieldPolicy,
        settings: KeyboardSettings,
        language: TypingLanguage,
    ): Layout {
        var layout = Layouts.qwerty()
        if (settings.numberRow) layout = LayoutTransforms.withNumberRow(layout)
        layout =
            if (settings.longPressForSymbols) {
                hintFirst(LayoutTransforms.withLongPressForSymbols(layout))
            } else {
                LayoutTransforms.withoutLongPressForSymbols(layout)
            }
        layout =
            when (policy.commaVariant) {
                CommaVariant.URL -> LayoutTransforms.forUrl(layout)
                CommaVariant.EMAIL -> LayoutTransforms.forEmail(layout)
                CommaVariant.NORMAL -> layout
            }
        if (language == TypingLanguage.AMHARIC && policy.amharicLookup) layout = forAmharic(layout)
        return layout
    }

    /** Puts a letter key's symbol hint first in its long-press panel so a long press yields the hint. */
    private fun hintFirst(layout: Layout): Layout =
        mapKeys(layout) { key ->
            val hint = key.hint
            if (key.style == KeyStyle.LETTER && hint != null && key.code > 0 && key.label.length == 1) {
                key.copy(moreKeys = listOf(MoreKey(hint)) + key.moreKeys.filter { it.label != hint })
            } else {
                key
            }
        }

    /** Amharic mode: the `.` key types ። on tap and its long-press offers Ethiopic punctuation. */
    fun forAmharic(layout: Layout): Layout =
        mapKeys(layout) { key ->
            if (key.code == '.'.code && key.style == KeyStyle.FUNCTIONAL) {
                key.copy(
                    code = ETHIOPIC_FULL_STOP.codePointAt(0),
                    label = ETHIOPIC_FULL_STOP,
                    moreKeys = ETHIOPIC_PERIOD_MORE_KEYS.map { MoreKey(it) },
                    moreKeysColumns = ETHIOPIC_PERIOD_MORE_KEYS.size,
                )
            } else {
                key
            }
        }

    /** Adds ብር as the first long-press option of every `$` key. */
    fun withBirr(layout: Layout): Layout =
        mapKeys(layout) { key ->
            if (key.code == '$'.code && key.moreKeys.none { it.label == BIRR }) {
                key.copy(moreKeys = listOf(MoreKey(BIRR, 0)) + key.moreKeys.filter { it.label != "₹" })
            } else {
                key
            }
        }

    private fun mapKeys(
        layout: Layout,
        transform: (Key) -> Key,
    ): Layout = layout.copy(rows = layout.rows.map { row -> row.copy(keys = row.keys.map(transform)) })
}
