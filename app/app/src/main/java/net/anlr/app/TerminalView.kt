package net.anlr.app

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.inputmethod.BaseInputConnection
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputConnection
import android.widget.OverScroller
import java.nio.charset.StandardCharsets
import kotlin.math.max

/**
 * Renders a [TerminalEmulator] and turns touch + key + IME input
 * into PTY bytes (v0.3 real terminal).
 *
 * Input model: this view IS the text editor — it is focusable, it
 * implements [onCreateInputConnection] so soft keyboards (Gboard)
 * deliver committed text here, and [onKeyDown] translates hardware
 * keys. Everything leaves through [ptyOutput] as UTF-8 bytes.
 *
 * One-shot modifiers: the activity's extra-keys bar arms [ctrlArmed]
 * / [altArmed]; the next character consumes them. [onModifierStateChanged]
 * lets the activity repaint its toggle buttons.
 */
class TerminalView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    companion object {
        private const val DEFAULT_BG = 0x0D1117
        private const val DEFAULT_FG = 0xC9D1D9
        private const val CURSOR_COLOR = 0x58A6FF
    }

    /** The emulator to render; set before the view is laid out. */
    var emulator: TerminalEmulator? = null
        set(value) {
            field = value
            scrollOffset = 0
            invalidate()
        }

    /** Sink for bytes destined for the PTY master (keystrokes, DA replies…). */
    var ptyOutput: ((ByteArray) -> Unit)? = null

    /** Notified after the grid size changes: (rows, cols). */
    var onSizeChangedListener: ((rows: Int, cols: Int) -> Unit)? = null

    /** Notified when CTRL/ALT arm state changes so the bar can repaint. */
    var onModifierStateChanged: (() -> Unit)? = null

    var ctrlArmed: Boolean = false
        set(value) { field = value; onModifierStateChanged?.invoke() }
    var altArmed: Boolean = false
        set(value) { field = value; onModifierStateChanged?.invoke() }

    /** Terminal font size in sp; changing it re-derives the grid. */
    var textSizeSp: Float = 14f
        set(value) {
            field = value
            applyTextSize()
            requestLayout()
            invalidate()
        }

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.MONOSPACE
    }
    private val bgPaint = Paint()

    private var charWidth: Float = 0f
    private var charHeight: Float = 0f
    private var baselineOffset: Float = 0f

    /** Lines the user has scrolled back into history (0 = live bottom). */
    private var scrollOffset: Int = 0

    private val scroller = OverScroller(context)
    private var flingRunnable: Runnable? = null

    init {
        isFocusable = true
        isFocusableInTouchMode = true
        applyTextSize()
    }

    private fun applyTextSize() {
        val density = resources.displayMetrics.scaledDensity
        paint.textSize = textSizeSp * density
        charWidth = paint.measureText("M")
        val fm = paint.fontMetrics
        charHeight = fm.descent - fm.ascent + fm.leading
        baselineOffset = -fm.ascent
        if (charHeight <= 0f) charHeight = paint.textSize * 1.2f
    }

    // ---- geometry -------------------------------------------------------

    /** Grid size for the current view size; 0 until first layout. */
    val gridCols: Int get() = if (width > 0 && charWidth > 0f) max(1, (width / charWidth).toInt()) else 0
    val gridRows: Int get() = if (height > 0 && charHeight > 0f) max(1, (height / charHeight).toInt()) else 0

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        val em = emulator ?: return
        val c = gridCols
        val r = gridRows
        if (c != em.cols || r != em.rows) {
            em.resize(c, r)
            onSizeChangedListener?.invoke(em.rows, em.cols)
        }
        clampScroll()
        invalidate()
    }

    private fun clampScroll() {
        val em = emulator ?: return
        scrollOffset = scrollOffset.coerceIn(0, em.scrollbackSize)
    }

    // ---- drawing ---------------------------------------------------------

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(rgb(DEFAULT_BG))
        val em = emulator ?: return
        val rows = em.rows
        val cols = em.cols
        if (rows <= 0 || cols <= 0 || charWidth <= 0f) return

        clampScroll()
        val total = em.totalLines()
        // Display window: the last (rows + scrollOffset) lines, minus offset.
        val bottomLine = total - scrollOffset // exclusive
        val topLine = max(0, bottomLine - rows)

        val cellRect = RectF()
        synchronized(em) {
            for (displayRow in 0 until rows) {
                val lineIndex = topLine + displayRow
                if (lineIndex >= total) break
                val y = displayRow * charHeight
                val baseline = y + baselineOffset
                var runStartCol = 0
                var runFg = Int.MIN_VALUE
                var runBg = Int.MIN_VALUE
                var runBold = false
                var runUnderline = false
                val runText = StringBuilder()

                fun flushRun(uptoCol: Int) {
                    if (runText.isEmpty()) return
                    val x0 = runStartCol * charWidth
                    val x1 = uptoCol * charWidth
                    if (runBg != Int.MIN_VALUE) {
                        bgPaint.color = runBg
                        cellRect.set(x0, y, x1, y + charHeight)
                        canvas.drawRect(cellRect, bgPaint)
                    }
                    paint.color = runFg
                    paint.isFakeBoldText = runBold
                    paint.isUnderlineText = runUnderline
                    canvas.drawText(runText.toString(), x0, baseline, paint)
                    runText.setLength(0)
                }

                for (col in 0 until cols) {
                    val cell = em.getCellAt(lineIndex, col)
                    var fg = if (cell.fg == TerminalEmulator.DEFAULT_COLOR) DEFAULT_FG else cell.fg
                    var bg = if (cell.bg == TerminalEmulator.DEFAULT_COLOR) DEFAULT_BG else cell.bg
                    if (cell.reverse) { val t = fg; fg = bg; bg = t }
                    val fgFull = rgb(fg)
                    val bgFull = if (bg == DEFAULT_BG) Int.MIN_VALUE else rgb(bg)
                    if (cell.codePoint == 0) {
                        // Blank: only its background matters.
                        if (bgFull != Int.MIN_VALUE) {
                            flushRun(col)
                            bgPaint.color = bgFull
                            cellRect.set(col * charWidth, y, (col + 1) * charWidth, y + charHeight)
                            canvas.drawRect(cellRect, bgPaint)
                            runFg = Int.MIN_VALUE
                        }
                        continue
                    }
                    if (fgFull != runFg || bgFull != runBg || cell.bold != runBold ||
                        cell.underline != runUnderline
                    ) {
                        flushRun(col)
                        runStartCol = col
                        runFg = fgFull; runBg = bgFull
                        runBold = cell.bold; runUnderline = cell.underline
                    }
                    runText.appendCodePoint(cell.codePoint)
                }
                flushRun(cols)
            }

            // Block cursor on the live screen, only when not scrolled back.
            if (hasFocus() && em.cursorVisible && scrollOffset == 0) {
                val cx = em.cursorCol * charWidth
                val cy = em.cursorRow * charHeight
                bgPaint.color = rgb(CURSOR_COLOR)
                cellRect.set(cx, cy, cx + charWidth, cy + charHeight)
                canvas.drawRect(cellRect, bgPaint)
                // Redraw the glyph under the cursor in background color.
                val under = em.cellAt(em.cursorRow, em.cursorCol)
                if (under.codePoint != 0) {
                    paint.color = rgb(DEFAULT_BG)
                    paint.isFakeBoldText = under.bold
                    paint.isUnderlineText = under.underline
                    canvas.drawText(
                        String(Character.toChars(under.codePoint)),
                        cx, cy + baselineOffset, paint
                    )
                }
            }
        }
        paint.isFakeBoldText = false
        paint.isUnderlineText = false
    }

    private fun rgb(rgb24: Int): Int = Color.rgb(
        (rgb24 shr 16) and 0xFF, (rgb24 shr 8) and 0xFF, rgb24 and 0xFF
    )

    // ---- touch: scroll back through history, tap to focus ---------------

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent): Boolean {
            stopFling()
            return true
        }

        override fun onScroll(
            e1: MotionEvent?, e2: MotionEvent, distanceX: Float, distanceY: Float
        ): Boolean {
            if (charHeight <= 0f) return false
            val em = emulator ?: return false
            val lines = (distanceY / charHeight).toInt()
            if (lines != 0) {
                scrollOffset = (scrollOffset + lines).coerceIn(0, em.scrollbackSize)
                invalidate()
            }
            return true
        }

        override fun onFling(
            e1: MotionEvent?, e2: MotionEvent, velocityX: Float, velocityY: Float
        ): Boolean {
            if (charHeight <= 0f) return false
            val em = emulator ?: return false
            stopFling()
            scroller.fling(
                0, scrollOffset, 0, -(velocityY / charHeight).toInt(),
                0, 0, 0, em.scrollbackSize
            )
            val step = object : Runnable {
                override fun run() {
                    if (scroller.computeScrollOffset()) {
                        scrollOffset = scroller.currY.coerceIn(0, em.scrollbackSize)
                        invalidate()
                        postOnAnimation(this)
                    } else {
                        flingRunnable = null
                    }
                }
            }
            flingRunnable = step
            postOnAnimation(step)
            return true
        }

        override fun onSingleTapUp(e: MotionEvent): Boolean {
            requestFocus()
            showKeyboard()
            return true
        }

        override fun onLongPress(e: MotionEvent) {
            copyVisibleScreen()
        }
    })

    private fun stopFling() {
        flingRunnable?.let { removeCallbacks(it) }
        flingRunnable = null
        if (!scroller.isFinished) scroller.forceFinished(true)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val handled = gestureDetector.onTouchEvent(event)
        return handled || super.onTouchEvent(event)
    }

    /** Long-press: copy the currently visible lines to the clipboard. */
    private fun copyVisibleScreen() {
        val em = emulator ?: return
        val sb = StringBuilder()
        synchronized(em) {
            val total = em.totalLines()
            val bottomLine = total - scrollOffset
            val topLine = max(0, bottomLine - em.rows)
            for (lineIndex in topLine until bottomLine) {
                val line = StringBuilder()
                for (col in 0 until em.cols) {
                    val cp = em.getCellAt(lineIndex, col).codePoint
                    if (cp != 0) line.appendCodePoint(cp) else line.append(' ')
                }
                sb.append(line.toString().trimEnd()).append('\n')
            }
        }
        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("ANLR terminal", sb.toString().trimEnd()))
    }

    fun showKeyboard() {
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE)
            as android.view.inputmethod.InputMethodManager
        imm.showSoftInput(this, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT)
    }

    // ---- byte output plumbing --------------------------------------------

    private fun send(bytes: ByteArray) {
        if (scrollOffset != 0) {
            // Typing always snaps back to the live screen.
            scrollOffset = 0
            invalidate()
        }
        ptyOutput?.invoke(bytes)
    }

    private fun sendText(s: String) = send(s.toByteArray(StandardCharsets.UTF_8))

    /** Send one character applying armed/hardware modifiers. */
    private fun sendChar(cp: Int, hardwareCtrl: Boolean, hardwareAlt: Boolean) {
        val ctrl = hardwareCtrl || ctrlArmed
        val alt = hardwareAlt || altArmed
        if (ctrlArmed) ctrlArmed = false
        if (altArmed) altArmed = false
        when {
            ctrl -> {
                val code = when (cp) {
                    in 'a'.code..'z'.code -> cp - 'a'.code + 1
                    in 'A'.code..'Z'.code -> cp - 'A'.code + 1
                    ' '.code -> 0
                    '2'.code -> 0
                    '3'.code, '['.code -> 0x1B
                    '4'.code, '\\'.code -> 0x1C
                    '5'.code, ']'.code -> 0x1D
                    '6'.code, '^'.code -> 0x1E
                    '7'.code, '_'.code, '/'.code -> 0x1F
                    '8'.code, '?'.code -> 0x7F
                    else -> return
                }
                send(byteArrayOf(code.toByte()))
            }
            alt -> {
                val payload = String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8)
                val out = ByteArray(payload.size + 1)
                out[0] = 0x1B
                payload.copyInto(out, 1)
                send(out)
            }
            else -> send(String(Character.toChars(cp)).toByteArray(StandardCharsets.UTF_8))
        }
    }

    /** Paste text honoring bracketed-paste mode when the guest asked for it. */
    fun pasteText(text: String) {
        val em = emulator
        if (em != null && em.bracketedPasteEnabled) {
            sendText("\u001B[200~" + text + "\u001B[201~")
        } else {
            sendText(text)
        }
    }

    /** Programmatic key injection for the extra-keys bar. */
    fun sendSpecialKey(sequence: String) = sendText(sequence)

    fun sendEscape() = send(byteArrayOf(0x1B))
    fun sendTab() = send(byteArrayOf(0x09))

    private fun cursorKey(up: Boolean, down: Boolean, right: Boolean, left: Boolean): String {
        val app = emulator?.cursorKeysApplicationMode == true
        val final = when {
            up -> 'A'; down -> 'B'; right -> 'C'; else -> 'D'
        }
        return if (app) "\u001BO$final" else "\u001B[$final"
    }

    fun sendArrowUp() = sendText(cursorKey(up = true, down = false, right = false, left = false))
    fun sendArrowDown() = sendText(cursorKey(up = false, down = true, right = false, left = false))
    fun sendArrowRight() = sendText(cursorKey(up = false, down = false, right = true, left = false))
    fun sendArrowLeft() = sendText(cursorKey(up = false, down = false, right = false, left = true))

    // ---- hardware keyboard -------------------------------------------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val ctrl = event.isCtrlPressed
        val alt = event.isAltPressed
        when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> { sendText("\r"); return true }
            KeyEvent.KEYCODE_DEL -> { send(byteArrayOf(0x7F)); return true }
            KeyEvent.KEYCODE_FORWARD_DEL -> { sendText("\u001B[3~"); return true }
            KeyEvent.KEYCODE_TAB -> {
                if (event.isShiftPressed) sendText("\u001B[Z") else sendTab()
                return true
            }
            KeyEvent.KEYCODE_ESCAPE -> { sendEscape(); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { sendArrowUp(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { sendArrowDown(); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { sendArrowRight(); return true }
            KeyEvent.KEYCODE_DPAD_LEFT -> { sendArrowLeft(); return true }
            KeyEvent.KEYCODE_PAGE_UP -> { sendText("\u001B[5~"); return true }
            KeyEvent.KEYCODE_PAGE_DOWN -> { sendText("\u001B[6~"); return true }
            KeyEvent.KEYCODE_MOVE_HOME -> { sendText("\u001B[H"); return true }
            KeyEvent.KEYCODE_MOVE_END -> { sendText("\u001B[F"); return true }
            KeyEvent.KEYCODE_INSERT -> { sendText("\u001B[2~"); return true }
            KeyEvent.KEYCODE_F1 -> { sendText("\u001BOP"); return true }
            KeyEvent.KEYCODE_F2 -> { sendText("\u001BOQ"); return true }
            KeyEvent.KEYCODE_F3 -> { sendText("\u001BOR"); return true }
            KeyEvent.KEYCODE_F4 -> { sendText("\u001BOS"); return true }
            KeyEvent.KEYCODE_F5 -> { sendText("\u001B[15~"); return true }
            KeyEvent.KEYCODE_F6 -> { sendText("\u001B[17~"); return true }
            KeyEvent.KEYCODE_F7 -> { sendText("\u001B[18~"); return true }
            KeyEvent.KEYCODE_F8 -> { sendText("\u001B[19~"); return true }
            KeyEvent.KEYCODE_F9 -> { sendText("\u001B[20~"); return true }
            KeyEvent.KEYCODE_F10 -> { sendText("\u001B[21~"); return true }
            KeyEvent.KEYCODE_F11 -> { sendText("\u001B[23~"); return true }
            KeyEvent.KEYCODE_F12 -> { sendText("\u001B[24~"); return true }
        }
        val unicode = event.getUnicodeChar(event.metaState)
        if (unicode != 0) {
            // getUnicodeChar already folds Ctrl+letter into control
            // codes on most keyboards; if it returns a plain letter
            // while Ctrl is held, apply the mapping ourselves.
            if (ctrl && unicode >= 0x20 && unicode != 0x7F) {
                sendChar(unicode, hardwareCtrl = true, hardwareAlt = alt)
            } else if (unicode == '\n'.code) {
                sendText("\r")
            } else {
                sendChar(unicode, hardwareCtrl = false, hardwareAlt = alt)
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean {
        // Swallow the ups of keys we consumed on the way down so the
        // framework doesn't also turn them into text.
        return when (keyCode) {
            KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_DEL, KeyEvent.KEYCODE_TAB, KeyEvent.KEYCODE_ESCAPE,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> true
            else -> super.onKeyUp(keyCode, event)
        }
    }

    // ---- IME (soft keyboard) --------------------------------------------

    override fun onCheckIsTextEditor(): Boolean = true

    override fun onCreateInputConnection(outAttrs: EditorInfo): InputConnection {
        outAttrs.inputType = EditorInfo.TYPE_CLASS_TEXT or
            EditorInfo.TYPE_TEXT_FLAG_NO_SUGGESTIONS or
            EditorInfo.TYPE_TEXT_VARIATION_VISIBLE_PASSWORD
        outAttrs.imeOptions = EditorInfo.IME_FLAG_NO_EXTRACT_UI or
            EditorInfo.IME_ACTION_NONE
        return object : BaseInputConnection(this, false) {
            override fun commitText(text: CharSequence?, newCursorPosition: Int): Boolean {
                if (text != null) {
                    if (ctrlArmed || altArmed) {
                        // Route single characters through the modifier path.
                        var i = 0
                        while (i < text.length) {
                            val cp = Character.codePointAt(text, i)
                            sendChar(cp, hardwareCtrl = false, hardwareAlt = false)
                            i += Character.charCount(cp)
                        }
                    } else {
                        var s = text.toString()
                        // Keyboards that commit "\n" mean Enter.
                        s = s.replace("\n", "\r")
                        sendText(s)
                    }
                }
                return true
            }

            override fun sendKeyEvent(event: KeyEvent): Boolean {
                if (event.action == KeyEvent.ACTION_DOWN) {
                    return this@TerminalView.dispatchKeyEvent(event)
                }
                return true
            }

            override fun deleteSurroundingText(beforeLength: Int, afterLength: Int): Boolean {
                repeat(beforeLength.coerceAtMost(64)) { send(byteArrayOf(0x7F)) }
                return true
            }

            override fun deleteSurroundingTextInCodePoints(
                beforeLength: Int, afterLength: Int
            ): Boolean = deleteSurroundingText(beforeLength, afterLength)

            override fun performEditorAction(actionCode: Int): Boolean {
                sendText("\r")
                return true
            }
        }
    }

    override fun onFocusChanged(gainFocus: Boolean, direction: Int, previouslyFocusedRect: android.graphics.Rect?) {
        super.onFocusChanged(gainFocus, direction, previouslyFocusedRect)
        invalidate()
    }
}
