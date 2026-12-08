package net.anlr.app

/**
 * A self-contained xterm/VT100-subset terminal emulator (v0.3).
 *
 * It consumes the raw byte stream coming off the PTY, maintains a
 * main screen + alternate screen, a scrollback ring for the main
 * screen, SGR colors/attributes, DEC private modes, and answers the
 * queries a guest program legitimately expects (DA, DSR) through
 * [onResponse]. [TerminalView] reads immutable [TermCell] snapshots
 * through [cellAt] / [getCellAt].
 *
 * Simplifications (deliberate, kept honest):
 *  - Every Unicode code point occupies exactly ONE cell (no wcwidth:
 *    CJK wide chars and combining sequences are not merged). Guest
 *    programs that measure width themselves still work; rendering of
 *    wide glyphs is slightly off but never corrupts the grid.
 *  - DECOM / origin mode (?6), custom tab stops, character sets
 *    (G0/G1 line-drawing) are consumed but not honored — the ASCII
 *    range prints as-is.
 *  - Mouse reporting modes are accepted and ignored (the view does
 *    its own touch scrolling instead).
 *
 * Threading: [feed] and every accessor are @Synchronized on this
 * instance; the view additionally wraps a whole frame draw in
 * `synchronized(emulator)`.
 */
class TerminalEmulator(
    cols: Int,
    rows: Int,
    private val scrollbackLines: Int = 2000,
    private val onResponse: (ByteArray) -> Unit,
    private val onBell: () -> Unit = {},
    private val onTitleChange: (String) -> Unit = {}
) {

    /** Immutable snapshot of one cell, as consumed by the view. */
    data class TermCell(
        val codePoint: Int,
        /** 24-bit RGB, or [DEFAULT_COLOR]. */
        val fg: Int,
        /** 24-bit RGB, or [DEFAULT_COLOR]. */
        val bg: Int,
        val bold: Boolean,
        val underline: Boolean,
        val reverse: Boolean
    )

    companion object {
        /** Sentinel for "use the view's default foreground/background". */
        const val DEFAULT_COLOR = -1

        /** Shared immutable blank cell returned for out-of-range reads. */
        val BLANK_CELL = TermCell(0, DEFAULT_COLOR, DEFAULT_COLOR, false, false, false)

        // Internal color encoding in cells: DEFAULT_COLOR (-1) stays;
        // palette index i (0..255) is stored as -(2 + i); anything
        // >= 0 is a literal 24-bit RGB value.
        private fun paletteEncoded(index: Int) = -(2 + index)

        private val PALETTE_16 = intArrayOf(
            0x000000, 0xCD0000, 0x00CD00, 0xCDCD00,
            0x0000EE, 0xCD00CD, 0x00CDCD, 0xE5E5E5,
            0x7F7F7F, 0xFF0000, 0x00FF00, 0xFFFF00,
            0x5C5CFF, 0xFF00FF, 0x00FFFF, 0xFFFFFF
        )
        private val CUBE_LEVELS = intArrayOf(0, 95, 135, 175, 215, 255)

        /** Decode a palette index (0..255) to 24-bit RGB. */
        fun paletteToRgb(index: Int): Int = when {
            index < 16 -> PALETTE_16[index]
            index < 232 -> {
                val n = index - 16
                val r = CUBE_LEVELS[n / 36]
                val g = CUBE_LEVELS[(n / 6) % 6]
                val b = CUBE_LEVELS[n % 6]
                (r shl 16) or (g shl 8) or b
            }
            else -> {
                val v = 8 + 10 * (index - 232)
                (v shl 16) or (v shl 8) or v
            }
        }
    }

    /** Mutable internal cell; never escapes the emulator. */
    private class Cell {
        var cp: Int = 0
        var fg: Int = DEFAULT_COLOR
        var bg: Int = DEFAULT_COLOR
        var bold: Boolean = false
        var dim: Boolean = false
        var underline: Boolean = false
        var reverse: Boolean = false
        var invisible: Boolean = false

        fun setFrom(o: Cell) {
            cp = o.cp; fg = o.fg; bg = o.bg; bold = o.bold; dim = o.dim
            underline = o.underline; reverse = o.reverse; invisible = o.invisible
        }

        fun clearWith(attr: Cell) {
            cp = 0
            fg = attr.fg; bg = attr.bg
            bold = false; dim = false; underline = false
            reverse = false; invisible = false
        }
    }

    private enum class State {
        GROUND, ESC, CSI, OSC, OSC_ESC, STRING, STRING_ESC, CHARSET, ESC_HASH
    }

    // ---- geometry ----------------------------------------------------
    @Volatile var cols: Int = cols.coerceAtLeast(1)
        private set
    @Volatile var rows: Int = rows.coerceAtLeast(1)
        private set

    // ---- screen state -------------------------------------------------
    private fun newLine(width: Int): Array<Cell> = Array(width) { Cell() }
    private fun newScreen(width: Int, height: Int): Array<Array<Cell>> =
        Array(height) { newLine(width) }

    private var mainScreen: Array<Array<Cell>> = newScreen(this.cols, this.rows)
    private var altScreen: Array<Array<Cell>> = newScreen(this.cols, this.rows)
    private var useAlt: Boolean = false
    private val scrollback = ArrayDeque<Array<Cell>>()

    private val screen: Array<Array<Cell>> get() = if (useAlt) altScreen else mainScreen

    // ---- cursor & current attributes ----------------------------------
    private var mCursorRow: Int = 0
    private var mCursorCol: Int = 0
    private var wrapPending: Boolean = false
    private var insertMode: Boolean = false
    private var newlineMode: Boolean = false
    private var autoWrap: Boolean = true
    private var mCursorVisible: Boolean = true
    private var screenReversed: Boolean = false

    var cursorKeysApplicationMode: Boolean = false
        private set
    var bracketedPasteEnabled: Boolean = false
        private set

    private var topMargin: Int = 0
    private var bottomMargin: Int = this.rows - 1

    /** Current rendition; fresh cells and erases inherit fg/bg from it. */
    private val curAttr = Cell()

    // Saved cursor (DECSET/ESC 7): position + rendition + wrap flag.
    private var savedRow = 0
    private var savedCol = 0
    private val savedAttr = Cell()
    private var savedWrap = false
    // Separate slot for the ?1049 save, kept independent like xterm's.
    private var savedRowAlt = 0
    private var savedColAlt = 0

    private var lastPrintedCp: Int = 0

    // ---- parser state ---------------------------------------------------
    private var state: State = State.GROUND
    private val csiParams = StringBuilder()
    private var csiPrefix: Char = 0.toChar()
    private var csiIntermediate = StringBuilder()
    private val oscBuffer = StringBuilder()
    private var escIntermediate: Char = 0.toChar()

    // Incremental UTF-8 decoder state.
    private var utf8Remaining = 0
    private var utf8CodePoint = 0
    private var utf8Min = 0

    // ==================================================================
    // Public read API (used by TerminalView)
    // ==================================================================

    @get:Synchronized
    val cursorRow: Int get() = mCursorRow

    @get:Synchronized
    val cursorCol: Int get() = mCursorCol

    @get:Synchronized
    val cursorVisible: Boolean get() = mCursorVisible

    /** Number of scrollback lines currently retained (main buffer only). */
    @get:Synchronized
    val scrollbackSize: Int get() = if (useAlt) 0 else scrollback.size

    /** Total display lines = scrollback + visible rows. */
    @Synchronized
    fun totalLines(): Int = scrollbackSize + rows

    /**
     * Snapshot of the cell at display [lineIndex] (0 = oldest
     * scrollback line; [scrollbackSize] = first visible row) and [col].
     */
    @Synchronized
    fun getCellAt(lineIndex: Int, col: Int): TermCell {
        if (col < 0 || col >= cols) return BLANK_CELL
        val sb = scrollbackSize
        val line: Array<Cell> = when {
            lineIndex < 0 -> return BLANK_CELL
            lineIndex < sb -> scrollback[lineIndex]
            lineIndex < sb + rows -> screen[lineIndex - sb]
            else -> return BLANK_CELL
        }
        if (col >= line.size) return BLANK_CELL
        return snapshot(line[col])
    }

    /** Snapshot of a cell in *screen* coordinates (no scrollback). */
    @Synchronized
    fun cellAt(row: Int, col: Int): TermCell {
        if (row < 0 || row >= rows || col < 0 || col >= cols) return BLANK_CELL
        return snapshot(screen[row][col])
    }

    private fun snapshot(c: Cell): TermCell {
        var fg = decodeColor(c.fg, c.bold)
        var bg = decodeColor(c.bg, false)
        // Dim: halve the intensity of an explicit foreground color.
        if (c.dim && fg != DEFAULT_COLOR) {
            fg = ((fg shr 16 and 0xFF) * 3 / 5 shl 16) or
                ((fg shr 8 and 0xFF) * 3 / 5 shl 8) or
                ((fg and 0xFF) * 3 / 5)
        }
        val rev = c.reverse != screenReversed
        return TermCell(
            codePoint = if (c.invisible) 0 else c.cp,
            fg = fg,
            bg = bg,
            bold = c.bold,
            underline = c.underline,
            reverse = rev
        )
    }

    private fun decodeColor(stored: Int, boldBrighten: Boolean): Int = when {
        stored == DEFAULT_COLOR -> DEFAULT_COLOR
        stored < 0 -> {
            var idx = -2 - stored
            if (boldBrighten && idx < 8) idx += 8
            paletteToRgb(idx)
        }
        else -> stored
    }

    // ==================================================================
    // Input pipeline
    // ==================================================================

    /** Feed raw PTY bytes. Safe to call from the reader thread. */
    @Synchronized
    fun feed(bytes: ByteArray, offset: Int = 0, length: Int = bytes.size) {
        var i = offset
        val end = (offset + length).coerceAtMost(bytes.size)
        while (i < end) {
            val b = bytes[i].toInt() and 0xFF
            i++
            when (state) {
                State.GROUND -> {
                    val cp = decodeUtf8(b)
                    if (cp >= 0) handleGround(cp)
                }
                State.ESC -> handleEsc(b)
                State.CSI -> {
                    if (handleCsi(b)) {
                        // sequence finished; resume UTF-8 cleanly
                        utf8Remaining = 0
                    }
                }
                State.OSC -> {
                    if (b == 0x07) { // BEL terminates OSC
                        finishOsc()
                        state = State.GROUND
                    } else if (b == 0x1B) {
                        state = State.OSC_ESC
                    } else if (b >= 0x20) {
                        oscBuffer.append(b.toChar())
                    }
                }
                State.OSC_ESC -> {
                    if (b == '\\'.code) finishOsc()
                    state = State.GROUND
                }
                State.STRING -> {
                    // DCS / SOS / PM / APC: swallow until ST or BEL.
                    if (b == 0x1B) state = State.STRING_ESC
                    else if (b == 0x07) state = State.GROUND
                }
                State.STRING_ESC -> {
                    state = State.GROUND
                }
                State.CHARSET -> {
                    // ESC ( X etc: exactly one designator char.
                    state = State.GROUND
                }
                State.ESC_HASH -> {
                    if (b == '8'.code) decaln()
                    state = State.GROUND
                }
            }
        }
    }

    /** Returns a code point, or -1 when more bytes are needed. */
    private fun decodeUtf8(b: Int): Int {
        if (utf8Remaining == 0) {
            return when {
                b < 0x80 -> b
                b in 0xC2..0xDF -> { utf8Remaining = 1; utf8CodePoint = b and 0x1F; utf8Min = 0x80; -1 }
                b in 0xE0..0xEF -> { utf8Remaining = 2; utf8CodePoint = b and 0x0F; utf8Min = 0x800; -1 }
                b in 0xF0..0xF4 -> { utf8Remaining = 3; utf8CodePoint = b and 0x07; utf8Min = 0x10000; -1 }
                else -> 0xFFFD // stray continuation / invalid lead
            }
        }
        if (b !in 0x80..0xBF) {
            // Broken sequence: emit replacement, reprocess this byte.
            utf8Remaining = 0
            val cp = decodeUtf8(b)
            return if (cp >= 0) cp else 0xFFFD
        }
        utf8CodePoint = (utf8CodePoint shl 6) or (b and 0x3F)
        utf8Remaining--
        if (utf8Remaining > 0) return -1
        val cp = utf8CodePoint
        return if (cp < utf8Min || cp > 0x10FFFF || cp in 0xD800..0xDFFF) 0xFFFD else cp
    }

    private fun handleGround(cp: Int) {
        when (cp) {
            0x07 -> onBell()
            0x08 -> { mCursorCol = maxOf(0, mCursorCol - 1); wrapPending = false }
            0x09 -> { tabForward(1); wrapPending = false }
            0x0A, 0x0B, 0x0C -> {
                lineFeed()
                if (newlineMode) mCursorCol = 0
                wrapPending = false
            }
            0x0D -> { mCursorCol = 0; wrapPending = false }
            0x0E, 0x0F -> Unit // SO/SI: charset shifts not honored
            0x18, 0x1A -> Unit // CAN/SUB: nothing pending to cancel here
            0x1B -> state = State.ESC
            else -> {
                if (cp < 0x20 || cp == 0x7F) return
                printChar(cp)
            }
        }
    }

    private fun handleEsc(b: Int) {
        when (b.toChar()) {
            '[' -> {
                csiParams.setLength(0); csiIntermediate.setLength(0)
                csiPrefix = 0.toChar(); state = State.CSI
            }
            ']' -> { oscBuffer.setLength(0); state = State.OSC }
            'P', 'X', '^', '_' -> state = State.STRING
            '(', ')', '*', '+' -> state = State.CHARSET
            '#' -> state = State.ESC_HASH
            '7' -> { saveCursor(); state = State.GROUND }
            '8' -> { restoreCursor(); state = State.GROUND }
            'c' -> { reset(); state = State.GROUND }
            'D' -> { lineFeed(); wrapPending = false; state = State.GROUND } // IND
            'E' -> { mCursorCol = 0; lineFeed(); wrapPending = false; state = State.GROUND } // NEL
            'M' -> { reverseIndex(); wrapPending = false; state = State.GROUND } // RI
            'H' -> state = State.GROUND // HTS: custom tab stops not kept
            '=', '>', '<' -> state = State.GROUND // keypad modes: ignore
            '%', ' ' -> { escIntermediate = b.toChar(); state = State.CHARSET }
            else -> state = State.GROUND // unknown escape: consume & ignore
        }
    }

    /** @return true when the CSI sequence is complete. */
    private fun handleCsi(b: Int): Boolean {
        return when {
            b in 0x30..0x3F -> { // parameter bytes: 0-9 ; : < = > ? 
                if (csiParams.isEmpty() && csiIntermediate.isEmpty() &&
                    (b == '?'.code || b == '>'.code || b == '!'.code)
                ) {
                    csiPrefix = b.toChar()
                } else {
                    csiParams.append(b.toChar())
                }
                false
            }
            b in 0x20..0x2F -> { csiIntermediate.append(b.toChar()); false }
            b in 0x40..0x7E -> { dispatchCsi(b.toChar()); true }
            b == 0x1B -> { state = State.ESC; true }
            else -> { state = State.GROUND; true } // stray byte: abort sequence
        }
    }

    private fun parseParams(): List<Int> {
        if (csiParams.isEmpty()) return emptyList()
        // ':' sub-parameters are flattened to ';' — good enough for the
        // SGR color forms guests actually emit (38:5:n / 38:2::r:g:b
        // collapse onto the ';' parse with empty fields as -1).
        val parts = csiParams.toString().replace(':', ';').split(';')
        return parts.map { p -> if (p.isEmpty()) -1 else (p.toIntOrNull() ?: -1) }
    }

    private fun param(list: List<Int>, idx: Int, default: Int): Int {
        val v = list.getOrElse(idx) { default }
        return if (v == -1) default else v
    }

    private fun dispatchCsi(final: Char) {
        val params = parseParams()
        val privateMode = csiPrefix == '?'
        wrapPendingFalseExcept(final)
        when (final) {
            '@' -> insertBlanks(param(params, 0, 1))
            'A' -> mCursorRow = maxOf(0, mCursorRow - param(params, 0, 1).atLeast1())
            'B' -> mCursorRow = minOf(rows - 1, mCursorRow + param(params, 0, 1).atLeast1())
            'C', 'a' -> mCursorCol = minOf(cols - 1, mCursorCol + param(params, 0, 1).atLeast1())
            'D' -> mCursorCol = maxOf(0, mCursorCol - param(params, 0, 1).atLeast1())
            'E' -> { mCursorRow = minOf(rows - 1, mCursorRow + param(params, 0, 1).atLeast1()); mCursorCol = 0 }
            'F' -> { mCursorRow = maxOf(0, mCursorRow - param(params, 0, 1).atLeast1()); mCursorCol = 0 }
            'G', '`' -> mCursorCol = (param(params, 0, 1) - 1).coerceIn(0, cols - 1)
            'H', 'f' -> {
                mCursorRow = (param(params, 0, 1) - 1).coerceIn(0, rows - 1)
                mCursorCol = (param(params, 1, 1) - 1).coerceIn(0, cols - 1)
            }
            'I' -> tabForward(param(params, 0, 1))
            'Z' -> tabBackward(param(params, 0, 1))
            'J' -> eraseInDisplay(param(params, 0, 0))
            'K' -> eraseInLine(param(params, 0, 0))
            'L' -> insertLines(param(params, 0, 1).atLeast1())
            'M' -> deleteLines(param(params, 0, 1).atLeast1())
            'P' -> deleteChars(param(params, 0, 1).atLeast1())
            'S' -> scrollUpRegion(topMargin, bottomMargin, param(params, 0, 1).atLeast1())
            'T' -> if (params.size <= 1) scrollDownRegion(topMargin, bottomMargin, param(params, 0, 1).atLeast1())
            'X' -> eraseChars(param(params, 0, 1).atLeast1())
            'b' -> repeatLastChar(param(params, 0, 1).atLeast1())
            'c' -> {
                if (csiPrefix == '>') {
                    respond("\u001B[>0;0;0c")
                } else if (!privateMode) {
                    respond("\u001B[?1;2c") // VT100 + AVO: our identity
                }
            }
            'd' -> mCursorRow = (param(params, 0, 1) - 1).coerceIn(0, rows - 1)
            'e' -> mCursorRow = minOf(rows - 1, mCursorRow + param(params, 0, 1).atLeast1())
            'h' -> setModes(params, true, privateMode)
            'l' -> setModes(params, false, privateMode)
            'm' -> applySgr(params)
            'n' -> deviceStatusReport(params)
            'q' -> Unit // cursor style (intermediate ' ') / LED state: accept
            'r' -> {
                val top = param(params, 0, 1)
                val bottom = param(params, 1, rows)
                if (top < bottom) {
                    topMargin = (top - 1).coerceIn(0, rows - 1)
                    bottomMargin = (bottom - 1).coerceIn(0, rows - 1)
                    mCursorRow = 0; mCursorCol = 0
                }
            }
            's' -> saveCursor()
            'u' -> restoreCursor()
            'p' -> if (csiIntermediate.contains('!')) softReset() // DECSTR
            't', 'x', 'R', 'y' -> Unit // window ops / reports we don't serve
            else -> Unit // unknown CSI: consume & ignore
        }
        state = State.GROUND
    }

    private fun wrapPendingFalseExcept(final: Char) {
        // Most CSI ops cancel a pending wrap; printing state is handled
        // in printChar itself. Keep it simple: cancel for everything
        // except SGR (color changes mid-wrap are common in prompts).
        if (final != 'm') wrapPending = false
    }

    private fun Int.atLeast1(): Int = if (this == 0) 1 else this

    private fun respond(s: String) {
        onResponse(s.toByteArray(Charsets.UTF_8))
    }

    private fun deviceStatusReport(params: List<Int>) {
        when (param(params, 0, 0)) {
            5 -> respond("\u001B[0n")
            6 -> respond("\u001B[${mCursorRow + 1};${mCursorCol + 1}R")
        }
    }

    // ---- modes ---------------------------------------------------------

    private fun setModes(params: List<Int>, set: Boolean, privateMode: Boolean) {
        val list = if (params.isEmpty()) listOf(0) else params
        for (raw in list) {
            val mode = if (raw == -1) 0 else raw
            if (privateMode) setPrivateMode(mode, set) else when (mode) {
                4 -> insertMode = set
                20 -> newlineMode = set
                else -> Unit
            }
        }
    }

    private fun setPrivateMode(mode: Int, set: Boolean) {
        when (mode) {
            1 -> cursorKeysApplicationMode = set
            5 -> screenReversed = set
            7 -> autoWrap = set
            12 -> Unit // cursor blinking: accept
            25 -> mCursorVisible = set
            47, 1047 -> switchBuffer(alt = set, clearAlt = mode == 1047)
            1048 -> if (set) saveCursor() else restoreCursor()
            1049 -> {
                if (set) {
                    savedRowAlt = mCursorRow; savedColAlt = mCursorCol
                    switchBuffer(alt = true, clearAlt = true)
                } else {
                    switchBuffer(alt = false, clearAlt = false)
                    mCursorRow = savedRowAlt.coerceIn(0, rows - 1)
                    mCursorCol = savedColAlt.coerceIn(0, cols - 1)
                }
            }
            1000, 1002, 1003, 1004, 1005, 1006, 1015, 1034, 1035, 1036, 1037 -> Unit // mouse/focus: accept, ignore
            2004 -> bracketedPasteEnabled = set
            else -> Unit
        }
    }

    private fun switchBuffer(alt: Boolean, clearAlt: Boolean) {
        if (alt == useAlt) {
            if (alt && clearAlt) clearScreen(altScreen)
            return
        }
        useAlt = alt
        if (alt && clearAlt) clearScreen(altScreen)
    }

    private fun clearScreen(scr: Array<Array<Cell>>) {
        for (r in scr.indices) for (c in scr[r].indices) scr[r][c].clearWith(curAttr)
    }

    // ---- SGR -----------------------------------------------------------

    private fun applySgr(params: List<Int>) {
        val list = if (params.isEmpty()) listOf(0) else params
        var i = 0
        while (i < list.size) {
            val p = if (list[i] == -1) 0 else list[i]
            when {
                p == 0 -> curAttr.setFrom(Cell())
                p == 1 -> curAttr.bold = true
                p == 2 -> curAttr.dim = true
                p == 3 -> Unit // italic: no italic face in the view; accept
                p == 4 -> curAttr.underline = true
                p == 5 -> Unit // blink: accept, not rendered
                p == 7 -> curAttr.reverse = true
                p == 8 -> curAttr.invisible = true
                p == 22 -> { curAttr.bold = false; curAttr.dim = false }
                p == 24 -> curAttr.underline = false
                p == 25 -> Unit
                p == 27 -> curAttr.reverse = false
                p == 28 -> curAttr.invisible = false
                p in 30..37 -> curAttr.fg = paletteEncoded(p - 30)
                p == 38 -> { i += consumeColor(list, i) { curAttr.fg = it } }
                p == 39 -> curAttr.fg = DEFAULT_COLOR
                p in 40..47 -> curAttr.bg = paletteEncoded(p - 40)
                p == 48 -> { i += consumeColor(list, i) { curAttr.bg = it } }
                p == 49 -> curAttr.bg = DEFAULT_COLOR
                p in 90..97 -> curAttr.fg = paletteEncoded(p - 90 + 8)
                p in 100..107 -> curAttr.bg = paletteEncoded(p - 100 + 8)
                else -> Unit
            }
            i++
        }
    }

    /**
     * Parse an extended color starting at list[i] == 38/48.
     * @return how many *extra* params were consumed beyond index i.
     */
    private fun consumeColor(list: List<Int>, i: Int, apply: (Int) -> Unit): Int {
        if (i + 1 >= list.size) return 0
        return when (list[i + 1]) {
            5 -> {
                if (i + 2 < list.size) {
                    val idx = list[i + 2]
                    if (idx in 0..255) apply(paletteEncoded(idx))
                    2
                } else 1
            }
            2 -> {
                if (i + 4 < list.size) {
                    val r = list[i + 2].coerceIn(0, 255)
                    val g = list[i + 3].coerceIn(0, 255)
                    val b = list[i + 4].coerceIn(0, 255)
                    apply((r shl 16) or (g shl 8) or b)
                    4
                } else {
                    // Incomplete truecolor: consume what is there.
                    (list.size - 1 - i).coerceAtLeast(1)
                }
            }
            else -> 1
        }
    }

    // ---- editing primitives ---------------------------------------------

    private fun printChar(cp: Int) {
        if (wrapPending) {
            wrapPending = false
            mCursorCol = 0
            lineFeed()
        }
        if (insertMode) insertBlanks(1)
        val cell = screen[mCursorRow][mCursorCol]
        cell.setFrom(curAttr)
        cell.cp = cp
        lastPrintedCp = cp
        if (mCursorCol == cols - 1) {
            if (autoWrap) wrapPending = true
            // else: cursor stays parked on the last column; the next
            // char overwrites it (handled since wrapPending is false).
        } else {
            mCursorCol++
        }
    }

    private fun repeatLastChar(n: Int) {
        if (lastPrintedCp == 0) return
        repeat(n) { printChar(lastPrintedCp) }
    }

    private fun lineFeed() {
        if (mCursorRow == bottomMargin) {
            scrollUpRegion(topMargin, bottomMargin, 1)
        } else if (mCursorRow < rows - 1) {
            mCursorRow++
        }
    }

    private fun reverseIndex() {
        if (mCursorRow == topMargin) {
            scrollDownRegion(topMargin, bottomMargin, 1)
        } else if (mCursorRow > 0) {
            mCursorRow--
        }
    }

    private fun tabForward(n: Int) {
        repeat(n) {
            val next = ((mCursorCol / 8) + 1) * 8
            mCursorCol = minOf(next, cols - 1)
        }
    }

    private fun tabBackward(n: Int) {
        repeat(n) {
            val prev = if (mCursorCol % 8 == 0) mCursorCol - 8 else (mCursorCol / 8) * 8
            mCursorCol = maxOf(0, prev)
        }
    }

    private fun scrollUpRegion(top: Int, bottom: Int, n: Int, allowScrollback: Boolean = true) {
        val scr = screen
        val count = minOf(n, bottom - top + 1)
        val pushToScrollback = allowScrollback && !useAlt && top == 0 && bottom == rows - 1
        for (k in 0 until count) {
            if (pushToScrollback) {
                scrollback.addLast(scr[top])
                while (scrollback.size > scrollbackLines) scrollback.removeFirst()
            }
            for (r in top until bottom) scr[r] = scr[r + 1]
            scr[bottom] = newLine(cols).also { line ->
                for (c in line.indices) line[c].clearWith(curAttr)
            }
        }
    }

    private fun scrollDownRegion(top: Int, bottom: Int, n: Int) {
        val scr = screen
        val count = minOf(n, bottom - top + 1)
        for (k in 0 until count) {
            for (r in bottom downTo top + 1) scr[r] = scr[r - 1]
            scr[top] = newLine(cols).also { line ->
                for (c in line.indices) line[c].clearWith(curAttr)
            }
        }
    }

    private fun insertLines(n: Int) {
        if (mCursorRow < topMargin || mCursorRow > bottomMargin) return
        scrollDownRegion(mCursorRow, bottomMargin, n)
    }

    private fun deleteLines(n: Int) {
        if (mCursorRow < topMargin || mCursorRow > bottomMargin) return
        // DL discards lines; they must not land in scrollback.
        scrollUpRegion(mCursorRow, bottomMargin, n, allowScrollback = false)
    }

    private fun insertBlanks(n: Int) {
        val line = screen[mCursorRow]
        val count = minOf(n, cols - mCursorCol)
        for (c in cols - 1 downTo mCursorCol + count) line[c].setFrom(line[c - count])
        for (c in mCursorCol until mCursorCol + count) line[c].clearWith(curAttr)
    }

    private fun deleteChars(n: Int) {
        val line = screen[mCursorRow]
        val count = minOf(n, cols - mCursorCol)
        for (c in mCursorCol until cols - count) line[c].setFrom(line[c + count])
        for (c in cols - count until cols) line[c].clearWith(curAttr)
    }

    private fun eraseChars(n: Int) {
        val line = screen[mCursorRow]
        val count = minOf(n, cols - mCursorCol)
        for (c in mCursorCol until mCursorCol + count) line[c].clearWith(curAttr)
    }

    private fun eraseInLine(mode: Int) {
        val line = screen[mCursorRow]
        when (mode) {
            0 -> for (c in mCursorCol until cols) line[c].clearWith(curAttr)
            1 -> for (c in 0..mCursorCol) line[c].clearWith(curAttr)
            2 -> for (c in 0 until cols) line[c].clearWith(curAttr)
        }
    }

    private fun eraseInDisplay(mode: Int) {
        val scr = screen
        when (mode) {
            0 -> {
                eraseInLine(0)
                for (r in mCursorRow + 1 until rows) {
                    for (c in 0 until cols) scr[r][c].clearWith(curAttr)
                }
            }
            1 -> {
                eraseInLine(1)
                for (r in 0 until mCursorRow) {
                    for (c in 0 until cols) scr[r][c].clearWith(curAttr)
                }
            }
            2 -> clearScreen(scr)
            3 -> scrollback.clear()
        }
    }

    private fun decaln() {
        val scr = screen
        for (r in 0 until rows) {
            for (c in 0 until cols) {
                scr[r][c].setFrom(curAttr)
                scr[r][c].cp = 'E'.code
            }
        }
    }

    private fun saveCursor() {
        savedRow = mCursorRow
        savedCol = mCursorCol
        savedAttr.setFrom(curAttr)
        savedWrap = wrapPending
    }

    private fun restoreCursor() {
        mCursorRow = savedRow.coerceIn(0, rows - 1)
        mCursorCol = savedCol.coerceIn(0, cols - 1)
        curAttr.setFrom(savedAttr)
        wrapPending = savedWrap
    }

    /** DECSTR soft reset: rendition/modes reset, content kept. */
    private fun softReset() {
        curAttr.setFrom(Cell())
        insertMode = false
        mCursorVisible = true
        topMargin = 0
        bottomMargin = rows - 1
        wrapPending = false
    }

    private fun finishOsc() {
        val s = oscBuffer.toString()
        val semi = s.indexOf(';')
        if (semi > 0) {
            when (s.substring(0, semi)) {
                "0", "1", "2" -> onTitleChange(s.substring(semi + 1))
                else -> Unit // palettes, hyperlinks, 52 clipboard…: ignore
            }
        }
    }

    // ==================================================================
    // Geometry / lifecycle
    // ==================================================================

    /**
     * Resize the grid. Simple clip/pad policy (no reflow): shrinking
     * vertically pushes the top lines into scrollback; growing pulls
     * blank lines at the bottom. Cursor is clamped into the new grid.
     */
    @Synchronized
    fun resize(newCols: Int, newRows: Int) {
        val nc = newCols.coerceAtLeast(1)
        val nr = newRows.coerceAtLeast(1)
        if (nc == cols && nr == rows) return

        fun resized(scr: Array<Array<Cell>>, isMain: Boolean): Array<Array<Cell>> {
            val out = newScreen(nc, nr)
            val copyRows = minOf(nr, scr.size)
            // When shrinking height on the main screen, bank the lines
            // that fall off the top into scrollback.
            var srcStart = 0
            if (isMain && nr < scr.size) {
                // Simple policy: lines falling off the top are banked
                // into scrollback; the cursor is clamped afterwards.
                val drop = scr.size - nr
                srcStart = drop
                for (r in 0 until drop) {
                    scrollback.addLast(copyLineWidth(scr[r], nc))
                }
                while (scrollback.size > scrollbackLines) scrollback.removeFirst()
            }
            for (r in 0 until copyRows) {
                val src = scr[r + srcStart]
                val dst = out[r]
                val w = minOf(nc, src.size)
                for (c in 0 until w) dst[c].setFrom(src[c])
            }
            return out
        }

        mainScreen = resized(mainScreen, isMain = true)
        altScreen = resized(altScreen, isMain = false)
        // Scrollback lines may be wider/narrower than the new grid;
        // normalize lazily in getCellAt via line.size checks. Widths
        // are re-padded here for uniformity:
        cols = nc
        rows = nr
        bottomMargin = minOf(bottomMargin, rows - 1)
        if (topMargin > bottomMargin) topMargin = bottomMargin
        mCursorRow = mCursorRow.coerceIn(0, rows - 1)
        mCursorCol = mCursorCol.coerceIn(0, cols - 1)
        wrapPending = false
    }

    private fun copyLineWidth(line: Array<Cell>, width: Int): Array<Cell> {
        val out = newLine(width)
        val w = minOf(width, line.size)
        for (c in 0 until w) out[c].setFrom(line[c])
        return out
    }

    /** Full reset (RIS / hard reset): content, modes, margins, parser. */
    @Synchronized
    fun reset() {
        scrollback.clear()
        useAlt = false
        mainScreen = newScreen(cols, rows)
        altScreen = newScreen(cols, rows)
        mCursorRow = 0
        mCursorCol = 0
        wrapPending = false
        insertMode = false
        newlineMode = false
        autoWrap = true
        mCursorVisible = true
        screenReversed = false
        cursorKeysApplicationMode = false
        bracketedPasteEnabled = false
        topMargin = 0
        bottomMargin = rows - 1
        curAttr.setFrom(Cell())
        savedRow = 0; savedCol = 0; savedAttr.setFrom(Cell()); savedWrap = false
        savedRowAlt = 0; savedColAlt = 0
        lastPrintedCp = 0
        state = State.GROUND
        utf8Remaining = 0
        csiParams.setLength(0)
        oscBuffer.setLength(0)
    }

}
