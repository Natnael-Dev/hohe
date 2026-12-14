package app.hohe.keyboard.ime

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.accessibility.AccessibilityEvent
import app.hohe.keyboard.core.engine.SwipeTrace
import app.hohe.keyboard.core.field.EnterAction
import app.hohe.keyboard.core.ime.KeyboardUiState
import app.hohe.keyboard.core.input.ShiftState
import app.hohe.keyboard.core.layout.GeometryParams
import app.hohe.keyboard.core.layout.GeometryResolver
import app.hohe.keyboard.core.layout.Key
import app.hohe.keyboard.core.layout.KeyCodes
import app.hohe.keyboard.core.layout.KeyStyle
import app.hohe.keyboard.core.layout.KeyboardPage
import app.hohe.keyboard.core.layout.LayoutFactory
import app.hohe.keyboard.core.layout.MoreKey
import app.hohe.keyboard.core.layout.ResolvedKey
import app.hohe.keyboard.core.layout.ResolvedKeyboard
import app.hohe.keyboard.core.settings.KeyboardSettings
import app.hohe.keyboard.core.theme.KeyboardTheme
import app.hohe.keyboard.core.theme.KeyboardThemes
import kotlin.math.abs
import kotlin.math.hypot

/** Callbacks from the key area to the input controller. */
interface KeyActionListener {
    fun onKeyDown(code: Int)

    fun onKey(
        code: Int,
        neighbours: String,
    )

    fun onText(text: String)

    fun onShiftDown()

    fun onShiftUp()

    fun onShiftHeld()

    fun onSpaceSlide(steps: Int)

    fun onDeleteWords(words: Int)

    /** A swipe typed over the English letters, with the finger's samples and the key centres. */
    fun onSwipe(trace: SwipeTrace)
}

/**
 * Draws the resolved layout on one canvas (keyboard-engine-architecture §2) and turns touches into
 * key events (§3). Holds no typing state; everything comes from [KeyboardUiState].
 */
class KeyboardView(
    context: Context,
    private val overlay: PopupOverlay,
) : View(context) {
    var listener: KeyActionListener? = null
    private var state: KeyboardUiState? = null
    private var settings = KeyboardSettings()
    private var theme: KeyboardTheme = KeyboardThemes.DAYLIGHT
    private var resolved: ResolvedKeyboard? = null
    private val density = resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER }
    private val icon = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()

    // ---- touch tracking ----
    internal enum class Mode { NONE, KEY, MORE_KEYS, SPACE_SLIDE, DELETE_SWIPE, REPEAT, CONSUMED, SWIPE }

    /** What a second finger landing does to the finger already down. */
    internal enum class PointerHandoff {
        /** Shift is held: the new key is typed at once and shift stays down. */
        CHORD,

        /** The first key is committed (or its repeat stopped) and the new finger takes over. */
        COMMIT_FIRST,

        /** A deliberate gesture (panel, space slide, delete swipe) keeps the touch. */
        KEEP_FIRST,
    }

    private class Pointer(
        val id: Int,
        var key: ResolvedKey,
        val downX: Float,
        val downY: Float,
        var mode: Mode = Mode.KEY,
        var slideSteps: Int = 0,
        var deleteWords: Int = 0,
        var lastX: Float = downX,
        var lastY: Float = downY,
        var panelMoved: Boolean = false,
        /** Every touch sample since the finger went down, in pixels; the swipe trace and the trail. */
        val xs: MutableList<Float> = ArrayList(),
        val ys: MutableList<Float> = ArrayList(),
        /** Letter keys entered after the first one. */
        var keysCrossed: Int = 0,
    )

    private var active: Pointer? = null
    private var pressed: ResolvedKey? = null
    private var shiftDownAt = 0L

    /** The finished swipe's trail, kept on screen while it fades out. */
    private var fadeXs = FloatArray(0)
    private var fadeYs = FloatArray(0)
    private var fadeStart = 0L
    private val trailPaint =
        Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }

    private val longPress = Runnable { onLongPress() }
    private val repeat =
        object : Runnable {
            override fun run() {
                val p = active ?: return
                if (p.key.key.code != KeyCodes.DELETE) return
                p.mode = Mode.REPEAT
                listener?.onKey(KeyCodes.DELETE, "")
                handler.postDelayed(this, REPEAT_INTERVAL_MS)
            }
        }
    private val shiftHeld = Runnable { listener?.onShiftHeld() }

    init {
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_YES
    }

    fun bind(
        newState: KeyboardUiState,
        newSettings: KeyboardSettings,
        newTheme: KeyboardTheme,
    ) {
        val relayout =
            state?.layout != newState.layout ||
                settings.heightMultiplier != newSettings.heightMultiplier ||
                settings.bottomSpaceDp != newSettings.bottomSpaceDp
        state = newState
        settings = newSettings
        theme = newTheme
        if (relayout) {
            cancelTouch()
            resolve(width)
            requestLayout()
        }
        invalidate()
    }

    private fun resolve(w: Int) {
        val s = state ?: return
        if (w <= 0) return
        val swDp = resources.configuration.smallestScreenWidthDp
        resolved =
            GeometryResolver.resolve(
                s.layout,
                w,
                density,
                GeometryParams(settings.heightMultiplier, swDp, settings.bottomSpaceDp.toFloat()),
            )
    }

    override fun onMeasure(
        widthMeasureSpec: Int,
        heightMeasureSpec: Int,
    ) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        if (resolved?.widthPx != w) resolve(w)
        val h = resolved?.heightPx?.toInt() ?: (KEYBOARD_FALLBACK_DP * density).toInt()
        setMeasuredDimension(w, h)
    }

    // ---- drawing ----

    override fun onDraw(canvas: Canvas) {
        val kb = resolved ?: return
        val s = state ?: return
        canvas.drawColor(theme.background)
        val corner = 6f * density
        for (rk in kb.keys) drawKey(canvas, rk, s, corner)
        drawSwipeTrail(canvas)
    }

    /** The live swipe follows the finger; a finished one fades out over [SWIPE_FADE_MS]. */
    private fun drawSwipeTrail(canvas: Canvas) {
        val live = active?.takeIf { it.mode == Mode.SWIPE && it.xs.size >= 2 }
        if (live != null) {
            drawTrail(canvas, live.xs.toFloatArray(), live.ys.toFloatArray(), 255)
            return
        }
        if (fadeStart == 0L || fadeXs.size < 2) return
        val t = (System.currentTimeMillis() - fadeStart).toFloat() / SWIPE_FADE_MS
        if (t >= 1f) {
            fadeStart = 0L
            return
        }
        drawTrail(canvas, fadeXs, fadeYs, ((1f - t) * 255).toInt())
        postInvalidateOnAnimation()
    }

    private fun drawTrail(
        canvas: Canvas,
        xs: FloatArray,
        ys: FloatArray,
        alpha: Int,
    ) {
        val path = Path()
        path.moveTo(xs[0], ys[0])
        // Quadratic segments through the midpoints keep the line smooth at fast, jerky turns.
        for (i in 1 until xs.size - 1) {
            path.quadTo(xs[i], ys[i], (xs[i] + xs[i + 1]) / 2f, (ys[i] + ys[i + 1]) / 2f)
        }
        path.lineTo(xs[xs.size - 1], ys[ys.size - 1])
        trailPaint.color = (theme.accent and 0x00FFFFFF) or (alpha.coerceIn(0, 255) shl 24)
        trailPaint.strokeWidth = SWIPE_TRAIL_DP * density
        canvas.drawPath(path, trailPaint)
    }

    /** True once the finger has crossed a second letter and travelled about a key width from where it went down. */
    private fun isSwipeTravel(
        p: Pointer,
        x: Float,
        y: Float,
    ): Boolean {
        if (p.keysCrossed < 1) return false
        val unit = letterKeyWidth() ?: return false
        return hypot(x - p.downX, y - p.downY) >= SWIPE_TRAVEL_KEYS * unit
    }

    private fun letterKeyWidth(): Float? =
        resolved
            ?.keys
            ?.firstOrNull { letterOf(it) != null }
            ?.drawRect
            ?.width

    /** The finished touch as a trace: samples plus every letter key's centre, all in pixels. */
    private fun swipeTrace(p: Pointer): SwipeTrace? {
        val kb = resolved ?: return null
        val unit = letterKeyWidth() ?: return null
        val centers =
            kb.keys
                .mapNotNull { rk ->
                    val c = letterOf(rk) ?: return@mapNotNull null
                    c to ((rk.drawRect.left + rk.drawRect.right) / 2f to (rk.drawRect.top + rk.drawRect.bottom) / 2f)
                }.toMap()
        return SwipeTrace(p.xs.toFloatArray(), p.ys.toFloatArray(), centers, unit)
    }

    private fun keyFill(
        key: Key,
        s: KeyboardUiState,
        isPressed: Boolean,
    ): Int {
        val fnStyle = key.style == KeyStyle.FUNCTIONAL || key.style == KeyStyle.SHIFT || key.style == KeyStyle.DELETE
        return when {
            key.style == KeyStyle.ENTER -> if (isPressed) KeyboardThemes.mix(theme.enter, theme.text, 0.2f) else theme.enter
            key.code == KeyCodes.LANGUAGE && s.amharicActive -> if (isPressed) theme.fnKeyPressed else theme.pill
            key.style == KeyStyle.SHIFT && s.shift == ShiftState.LOCKED -> theme.fnKeyPressed
            fnStyle -> if (isPressed) theme.fnKeyPressed else theme.fnKey
            else -> if (isPressed) theme.keyPressed else theme.key
        }
    }

    private fun drawKey(
        canvas: Canvas,
        rk: ResolvedKey,
        s: KeyboardUiState,
        corner: Float,
    ) {
        val key = rk.key
        val r = rk.drawRect
        // Letter and digit keys get the rounder shape; function keys keep the base radius.
        val radius = if (key.style == KeyStyle.LETTER) LETTER_CORNER_DP * density else corner
        val isPressed = pressed === rk
        rect.set(r.left, r.top, r.right, r.bottom)
        if (isPressed && key.style == KeyStyle.LETTER) rect.inset(r.width * 0.015f, r.height * 0.015f)
        if (settings.keyBorders && theme.keyShadow != null) {
            fill.color = theme.keyShadow!!
            rect.offset(0f, density)
            canvas.drawRoundRect(rect, radius, radius, fill)
            rect.offset(0f, -density)
        }
        fill.color = keyFill(key, s, isPressed)
        canvas.drawRoundRect(rect, radius, radius, fill)
        theme.outline?.let {
            fill.style = Paint.Style.STROKE
            fill.strokeWidth = 1.5f * density
            fill.color = it
            canvas.drawRoundRect(rect, radius, radius, fill)
            fill.style = Paint.Style.FILL
        }
        drawContent(canvas, rk, s)
    }

    private fun letterSize(r: ResolvedKey): Float = r.drawRect.height * 0.46f * settings.keyTextSize

    private fun drawContent(
        canvas: Canvas,
        rk: ResolvedKey,
        s: KeyboardUiState,
    ) {
        val key = rk.key
        val r = rk.drawRect
        val cx = (r.left + r.right) / 2
        val cy = (r.top + r.bottom) / 2
        val fnColor = theme.fnText
        icon.color = fnColor
        val iconSize = Icons.fit(r.width, r.height, 0.5f)
        when {
            key.style == KeyStyle.SHIFT || key.code == KeyCodes.SHIFT -> {
                val ic =
                    when (s.shift) {
                        ShiftState.OFF -> Icon.SHIFT
                        ShiftState.LOCKED -> Icon.CAPS_LOCK
                        else -> Icon.SHIFT_FILLED
                    }
                Icons.draw(canvas, ic, cx, cy, iconSize, icon)
            }
            key.code == KeyCodes.DELETE -> Icons.draw(canvas, Icon.BACKSPACE, cx, cy, iconSize, icon)
            key.code == KeyCodes.ENTER -> drawEnter(canvas, rk, s.enterAction)
            key.code == KeyCodes.SPACE -> {
                label.typeface = if (s.amharicActive) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
                label.color = if (s.amharicActive) theme.accent else theme.spaceLabel
                label.textSize = r.height * 0.3f * settings.keyTextSize
                val text = if (s.amharicActive) "አማርኛ" else "English"
                canvas.drawText(text, cx, baseline(cy), label)
            }
            key.code == KeyCodes.LANGUAGE -> {
                label.typeface = Typeface.DEFAULT
                label.color = if (s.amharicActive) theme.onPill else fnColor
                label.textSize = letterSize(rk) * 0.95f
                canvas.drawText("ሕ", cx, baseline(cy - r.height * 0.06f), label)
                fill.color = if (s.amharicActive) theme.indicator else theme.langOff
                val bw = r.width * 0.48f
                val by = r.bottom - r.height * 0.18f
                rect.set(cx - bw / 2, by, cx + bw / 2, by + 3f * density)
                canvas.drawRoundRect(rect, 1.5f * density, 1.5f * density, fill)
            }
            key.code == KeyCodes.EMOJI -> Icons.draw(canvas, Icon.EMOJI, cx, cy, iconSize, icon)
            else -> drawLabel(canvas, rk, s)
        }
    }

    private fun drawLabel(
        canvas: Canvas,
        rk: ResolvedKey,
        s: KeyboardUiState,
    ) {
        val key = rk.key
        val r = rk.drawRect
        val cx = (r.left + r.right) / 2
        val cy = (r.top + r.bottom) / 2
        val isLetter = key.style == KeyStyle.LETTER
        val text = displayLabel(key, s)
        label.typeface = Typeface.DEFAULT
        label.color = if (isLetter) theme.text else theme.fnText
        val single = text.codePointCount(0, text.length) <= 1
        label.textSize = if (single) letterSize(rk) else letterSize(rk) * 0.62f
        if (key.code == ','.code && key.style == KeyStyle.FUNCTIONAL) {
            icon.color = theme.hint
            Icons.draw(canvas, Icon.EMOJI, cx, r.top + r.height * 0.26f, r.height * 0.26f, icon)
            canvas.drawText(text, cx, baseline(cy + r.height * 0.1f), label)
            return
        }
        canvas.drawText(text, cx, baseline(cy), label)
        val hint = key.hint
        if (hint != null && s.page == KeyboardPage.LETTERS && hint.length <= 2) {
            label.color = theme.hint
            label.textSize = letterSize(rk) * 0.42f
            canvas.drawText(hint, r.right - 7f * density, r.top + 4f * density + label.textSize, label)
        }
        val fullStop = key.code == '.'.code || key.code == LayoutFactory.ETHIOPIC_FULL_STOP.codePointAt(0)
        if (fullStop && key.moreKeys.isNotEmpty() && key.style == KeyStyle.FUNCTIONAL) {
            fill.color = theme.hint
            val t = 4f * density
            val path = android.graphics.Path()
            path.moveTo(r.right - 3f * density - t, r.top + 3f * density)
            path.lineTo(r.right - 3f * density, r.top + 3f * density)
            path.lineTo(r.right - 3f * density, r.top + 3f * density + t)
            path.close()
            canvas.drawPath(path, fill)
        }
    }

    private fun displayLabel(
        key: Key,
        s: KeyboardUiState,
    ): String =
        if (key.style == KeyStyle.LETTER && s.page == KeyboardPage.LETTERS && s.shift != ShiftState.OFF) {
            key.label.uppercase()
        } else {
            key.label
        }

    private fun drawEnter(
        canvas: Canvas,
        rk: ResolvedKey,
        action: EnterAction,
    ) {
        val r = rk.drawRect
        val cx = (r.left + r.right) / 2
        val cy = (r.top + r.bottom) / 2
        icon.color = theme.enterText
        val ic =
            when (action) {
                EnterAction.NEWLINE -> Icon.ENTER
                EnterAction.SEARCH -> Icon.SEARCH
                EnterAction.SEND -> Icon.SEND
                EnterAction.NEXT -> Icon.NEXT
                EnterAction.PREVIOUS -> Icon.PREVIOUS
                EnterAction.DONE -> Icon.DONE
                EnterAction.GO -> Icon.GO
            }
        Icons.draw(canvas, ic, cx, cy, Icons.fit(r.width, r.height, 0.48f), icon)
    }

    private fun baseline(cy: Float): Float = cy - (label.descent() + label.ascent()) / 2

    // ---- touch ----

    private fun keyAt(
        x: Float,
        y: Float,
    ): ResolvedKey? {
        val kb = resolved ?: return null
        return kb.keys.firstOrNull { k ->
            x >= k.hitRect.left && x < k.hitRect.right && y >= k.hitRect.top && y < k.hitRect.bottom
        } ?: kb.keys.minByOrNull { k ->
            hypot(x - (k.hitRect.left + k.hitRect.right) / 2, y - (k.hitRect.top + k.hitRect.bottom) / 2)
        }
    }

    /** Nearby letter keys for proximity correction, nearest first, excluding [hit]. */
    private fun neighbours(
        hit: ResolvedKey,
        x: Float,
        y: Float,
    ): String {
        val kb = resolved ?: return ""
        val radius = hit.drawRect.width * 1.6f
        return kb.keys
            .asSequence()
            .filter { it !== hit && it.key.style == KeyStyle.LETTER && it.key.label.length == 1 && it.key.label[0].isLetter() }
            .map { it to hypot(x - (it.drawRect.left + it.drawRect.right) / 2, y - (it.drawRect.top + it.drawRect.bottom) / 2) }
            .filter { it.second <= radius }
            .sortedBy { it.second }
            .take(4)
            .joinToString("") { it.first.key.label }
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        val idx = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> down(event.getPointerId(idx), event.getX(idx), event.getY(idx))
            MotionEvent.ACTION_POINTER_DOWN -> {
                val p = active
                when (if (p == null) null else handoffFor(p.mode, p.key.key.code)) {
                    null -> down(event.getPointerId(idx), event.getX(idx), event.getY(idx))
                    PointerHandoff.COMMIT_FIRST -> {
                        release(p!!, p.downX, p.downY)
                        down(event.getPointerId(idx), event.getX(idx), event.getY(idx))
                    }
                    PointerHandoff.CHORD -> {
                        // Shift held + letter: type the letter now; shift stays down for chording.
                        // Other keys are ignored, so brushing ?123 or delete while shifting is harmless.
                        val rk = keyAt(event.getX(idx), event.getY(idx))
                        if (rk != null && chordsWithShift(rk.key.style)) {
                            listener?.onKeyDown(rk.key.code)
                            listener?.onKey(rk.key.code, "")
                        }
                    }
                    PointerHandoff.KEEP_FIRST -> Unit
                }
            }
            MotionEvent.ACTION_MOVE -> {
                val p = active ?: return true
                val i = event.findPointerIndex(p.id)
                if (i >= 0) move(p, event.getX(i), event.getY(i))
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> {
                val p = active ?: return true
                if (event.getPointerId(idx) == p.id) release(p, event.getX(idx), event.getY(idx))
            }
            MotionEvent.ACTION_CANCEL -> cancelTouch()
        }
        return true
    }

    private fun down(
        id: Int,
        x: Float,
        y: Float,
    ) {
        val rk = keyAt(x, y) ?: return
        val p = Pointer(id, rk, x, y)
        p.xs += x
        p.ys += y
        active = p
        press(rk)
        val code = rk.key.code
        listener?.onKeyDown(code)
        when {
            code == KeyCodes.SHIFT -> {
                shiftDownAt = System.currentTimeMillis()
                listener?.onShiftDown()
                handler.postDelayed(shiftHeld, SHIFT_LOCK_MS)
            }
            code == KeyCodes.DELETE -> handler.postDelayed(repeat, REPEAT_START_MS)
            rk.key.moreKeys.isNotEmpty() -> handler.postDelayed(longPress, settings.longPressDelayMs.toLong())
        }
    }

    private fun press(rk: ResolvedKey?) {
        pressed = rk
        if (rk != null && settings.keyPopup && rk.key.style == KeyStyle.LETTER) {
            overlay.showPreview(rk, displayLabel(rk.key, state ?: return), theme, offsetY())
        } else {
            overlay.hidePreview()
        }
        invalidate()
    }

    private fun move(
        p: Pointer,
        x: Float,
        y: Float,
    ) {
        val dx = x - p.downX
        if (p.xs.size < MAX_SWIPE_SAMPLES) {
            p.xs += x
            p.ys += y
        }
        if (p.mode == Mode.SWIPE) invalidate()
        if (p.mode == Mode.KEY) {
            p.lastX = x
            p.lastY = y
        }
        when (p.mode) {
            Mode.MORE_KEYS ->
                // Keep the default (first) item until the finger really moves after the panel opens.
                if (p.panelMoved || hypot(x - p.lastX, y - p.lastY) > touchSlop) {
                    p.panelMoved = true
                    overlay.selectMoreKeyAt(x, y + offsetY())
                }
            Mode.SPACE_SLIDE -> {
                val steps = (dx / (SLIDE_STEP_DP * density)).toInt()
                if (steps != p.slideSteps) {
                    listener?.onSpaceSlide(steps - p.slideSteps)
                    p.slideSteps = steps
                }
            }
            Mode.DELETE_SWIPE -> {
                val words = ((-dx) / (DELETE_WORD_DP * density)).toInt().coerceAtLeast(1)
                if (words != p.deleteWords) {
                    p.deleteWords = words
                    overlay.showBanner(context.getString(app.hohe.keyboard.R.string.ime_delete_words, words), theme)
                }
            }
            Mode.KEY -> {
                val code = p.key.key.code
                if (code == KeyCodes.SPACE && settings.spaceCursorControl && abs(dx) > touchSlop * 1.5f) {
                    handler.removeCallbacks(longPress)
                    p.mode = Mode.SPACE_SLIDE
                } else if (code == KeyCodes.DELETE && settings.swipeToDelete && dx < -touchSlop * 1.5f) {
                    handler.removeCallbacks(repeat)
                    p.mode = Mode.DELETE_SWIPE
                    p.deleteWords = 1
                    overlay.showBanner(context.getString(app.hohe.keyboard.R.string.ime_delete_words, 1), theme)
                } else if (p.key.key.style == KeyStyle.LETTER) {
                    val now = keyAt(x, y)
                    if (now != null && now !== p.key && now.key.style == KeyStyle.LETTER) {
                        handler.removeCallbacks(longPress)
                        p.key = now
                        p.keysCrossed++
                        press(now)
                        if (now.key.moreKeys.isNotEmpty()) handler.postDelayed(longPress, settings.longPressDelayMs.toLong())
                        // Two letters and about a key width of travel make a swipe; a tap that slips onto a neighbour does not.
                        if (settings.swipeTyping && isSwipeTravel(p, x, y) && state?.amharicActive != true) {
                            handler.removeCallbacks(longPress)
                            p.mode = Mode.SWIPE
                            overlay.hidePreview()
                        }
                    }
                }
            }
            Mode.SWIPE -> {
                val now = keyAt(x, y)
                if (now != null && now !== p.key && now.key.style == KeyStyle.LETTER) {
                    p.key = now
                    p.keysCrossed++
                    press(now)
                }
            }
            else -> Unit
        }
    }

    private fun release(
        p: Pointer,
        x: Float,
        y: Float,
    ) {
        handler.removeCallbacks(longPress)
        handler.removeCallbacks(repeat)
        handler.removeCallbacks(shiftHeld)
        val code = p.key.key.code
        when (p.mode) {
            Mode.KEY -> {
                if (code == KeyCodes.SHIFT) {
                    listener?.onShiftUp()
                } else {
                    sendAccessibility(p.key.key)
                    listener?.onKey(code, if (p.key.key.style == KeyStyle.LETTER) neighbours(p.key, x, y) else "")
                }
            }
            Mode.MORE_KEYS -> overlay.selectedMoreKey()?.let { commitMoreKey(it) }
            Mode.DELETE_SWIPE -> listener?.onDeleteWords(p.deleteWords)
            Mode.SWIPE -> {
                fadeXs = p.xs.toFloatArray()
                fadeYs = p.ys.toFloatArray()
                fadeStart = System.currentTimeMillis()
                swipeTrace(p)?.let { listener?.onSwipe(it) }
            }
            Mode.REPEAT, Mode.SPACE_SLIDE, Mode.CONSUMED, Mode.NONE -> Unit
        }
        if (code == KeyCodes.SHIFT && p.mode != Mode.KEY) listener?.onShiftUp()
        overlay.hideAll()
        active = null
        pressed = null
        invalidate()
    }

    private fun onLongPress() {
        val p = active ?: return
        if (p.mode != Mode.KEY) return
        val key = p.key.key
        val more = key.moreKeys
        if (more.isEmpty()) return
        val direct = key.flags.noPanelAutoMoreKey || (more.size == 1 && more[0].code < 0)
        if (direct) {
            p.mode = Mode.CONSUMED
            overlay.hideAll()
            pressed = null
            invalidate()
            listener?.onKey(more[0].code, "")
            return
        }
        val s = state ?: return
        val upper = key.style == KeyStyle.LETTER && s.page == KeyboardPage.LETTERS && s.shift != ShiftState.OFF
        val items = more.map { if (upper) it.copy(label = it.label.uppercase()) else it }
        p.mode = Mode.MORE_KEYS
        overlay.hidePreview()
        overlay.showMoreKeys(p.key, items, key.moreKeysColumns, theme, offsetY(), width)
        performHapticFeedback(android.view.HapticFeedbackConstants.LONG_PRESS)
    }

    private fun commitMoreKey(m: MoreKey) {
        when {
            m.code < 0 -> listener?.onKey(m.code, "")
            m.code == 0 || m.label.codePointCount(0, m.label.length) > 1 -> listener?.onText(m.label)
            else -> listener?.onKey(m.code, "")
        }
    }

    private fun cancelTouch() {
        handler.removeCallbacks(longPress)
        handler.removeCallbacks(repeat)
        if (active?.key?.key?.code == KeyCodes.SHIFT) listener?.onShiftUp()
        handler.removeCallbacks(shiftHeld)
        active = null
        pressed = null
        overlay.hideAll()
    }

    override fun onDetachedFromWindow() {
        cancelTouch()
        super.onDetachedFromWindow()
    }

    /** Distance from the overlay's top to this view's top, for drawing popups in overlay space. */
    private fun offsetY(): Float {
        val a = IntArray(2)
        val b = IntArray(2)
        getLocationInWindow(a)
        overlay.getLocationInWindow(b)
        return (a[1] - b[1]).toFloat()
    }

    private fun sendAccessibility(key: Key) {
        if (!isAttachedToWindow) return
        val am = context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? android.view.accessibility.AccessibilityManager
        if (am?.isEnabled == true) {
            @Suppress("DEPRECATION")
            val e = AccessibilityEvent.obtain(AccessibilityEvent.TYPE_VIEW_CLICKED)
            e.text.add(KeyDescriptions.describe(context, key))
            am.sendAccessibilityEvent(e)
        }
    }

    companion object {
        /**
         * Two-thumb typing: any key still down when the next finger lands is committed first (in
         * press order), so no key is dropped. Only shift chords, and only a gesture already in
         * progress keeps the touch and ignores the extra finger.
         */
        internal fun handoffFor(
            firstMode: Mode,
            firstCode: Int,
        ): PointerHandoff =
            when {
                firstCode == KeyCodes.SHIFT && firstMode == Mode.KEY -> PointerHandoff.CHORD
                firstMode in COMMITTABLE -> PointerHandoff.COMMIT_FIRST
                else -> PointerHandoff.KEEP_FIRST
            }

        /** Keys typed while shift is held (chording): letters only, as before two-thumb handoff. */
        internal fun chordsWithShift(style: KeyStyle): Boolean = style == KeyStyle.LETTER

        private val COMMITTABLE = setOf(Mode.KEY, Mode.REPEAT, Mode.CONSUMED, Mode.NONE, Mode.SWIPE)

        /** Travel, in key widths, a touch must make across a second letter before it counts as a swipe. */
        internal const val SWIPE_TRAVEL_KEYS = 0.8f

        /** Touch samples kept per swipe; enough for any realistic gesture. */
        internal const val MAX_SWIPE_SAMPLES = 1000

        /** Width of the trail that follows the finger, in dp. */
        internal const val SWIPE_TRAIL_DP = 8f

        /** How long a finished swipe's trail takes to fade out. */
        internal const val SWIPE_FADE_MS = 350L

        /** The lowercase ASCII letter a key types, or null for any other key. */
        internal fun letterOf(rk: ResolvedKey): Char? {
            val c = rk.key.code
            if (rk.key.style != KeyStyle.LETTER) return null
            return when (c) {
                in 'a'.code..'z'.code -> c.toChar()
                in 'A'.code..'Z'.code -> (c + 32).toChar()
                else -> null
            }
        }

        const val REPEAT_START_MS = 400L
        const val REPEAT_INTERVAL_MS = 50L
        const val SHIFT_LOCK_MS = 1200L
        const val SLIDE_STEP_DP = 12f
        const val DELETE_WORD_DP = 28f
        const val KEYBOARD_FALLBACK_DP = 240f
        const val LETTER_CORNER_DP = 12f
    }
}
