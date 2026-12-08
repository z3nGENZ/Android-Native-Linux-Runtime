package net.anlr.app

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.system.Os
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.FileDescriptor
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import kotlin.concurrent.thread

/**
 * Terminal screen (v0.3): a REAL terminal, Termux-style.
 *
 * The guest shell (PRoot → Debian bash) is spawned on a native PTY via
 * [NativeBridge.nativeCreatePtySubprocess]; output bytes feed a
 * [TerminalEmulator] (VT100/xterm subset) rendered by [TerminalView],
 * and keystrokes — soft keyboard, hardware keys, and the extra-keys
 * bar — go back to the PTY master. Full-screen programs (vim, top,
 * less, htop) now work because the guest has a genuine tty with a
 * real window size.
 *
 * Layout is built in code: top bar / terminal view / extra-keys row.
 */
class TerminalActivity : Activity() {

    private lateinit var termView: TerminalView
    private lateinit var emulator: TerminalEmulator
    private lateinit var titleView: TextView

    private var masterFd: Int = -1
    private var childPid: Int = -1
    private var ptyIn: FileInputStream? = null
    private var ptyOut: FileOutputStream? = null
    private val writeLock = Any()

    @Volatile private var sessionAlive = false
    @Volatile private var destroyed = false

    private lateinit var ctrlButton: Button
    private lateinit var altButton: Button

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!RootfsInstaller.isInstalled(filesDir)) {
            Toast.makeText(this, "Debian is not installed yet", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        setContentView(buildLayout())

        emulator = TerminalEmulator(
            cols = 80,
            rows = 24,
            scrollbackLines = 2000,
            onResponse = { bytes -> writeToPty(bytes) },
            onTitleChange = { title ->
                runOnUiThread { if (!destroyed) titleView.text = title }
            }
        )
        termView.emulator = emulator
        termView.ptyOutput = { bytes -> writeToPty(bytes) }
        termView.onSizeChangedListener = { rows, cols ->
            if (masterFd >= 0) {
                try {
                    NativeBridge.nativeSetPtyWindowSize(masterFd, rows, cols)
                } catch (e: Exception) {
                    // PTY already gone; the reader thread will report it.
                }
            }
        }
        termView.onModifierStateChanged = { refreshModifierButtons() }

        termView.requestFocus()
        startSession()
    }

    // ------------------------------------------------------------------
    // Layout (in code — no XML for the v0.3 terminal)
    // ------------------------------------------------------------------

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun buildLayout(): View {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.rgb(0x0D, 0x11, 0x17))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // Top bar
        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.rgb(0x16, 0x1B, 0x22))
            setPadding(dp(12), dp(8), dp(12), dp(8))
        }
        titleView = TextView(this).apply {
            text = "Debian — root@android (PRoot)"
            setTextColor(Color.WHITE)
            textSize = 15f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        bar.addView(titleView)
        val closeBtn = Button(this).apply {
            text = "Close"
            setTextColor(Color.rgb(0xF8, 0x71, 0x71))
            background = roundedBg(Color.TRANSPARENT, Color.rgb(0xF8, 0x71, 0x71))
            setOnClickListener { finish() }
        }
        bar.addView(closeBtn)
        root.addView(bar)

        // Terminal
        termView = TerminalView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        root.addView(termView)

        // Extra-keys bar
        root.addView(buildExtraKeysBar())
        return root
    }

    private fun roundedBg(fill: Int, stroke: Int): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(8).toFloat()
            setColor(fill)
            setStroke(dp(1), stroke)
        }

    private fun keyButton(label: String, onClick: () -> Unit): Button =
        Button(this).apply {
            text = label
            textSize = 12f
            setTextColor(Color.rgb(0xC9, 0xD1, 0xD9))
            background = roundedBg(Color.rgb(0x21, 0x26, 0x2D), Color.rgb(0x30, 0x36, 0x3D))
            minWidth = dp(44)
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginEnd = dp(6) }
            setOnClickListener { onClick() }
        }

    private fun buildExtraKeysBar(): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(6), dp(6), dp(6), dp(6))
        }
        val scroll = HorizontalScrollView(this).apply {
            setBackgroundColor(Color.rgb(0x16, 0x1B, 0x22))
            isHorizontalScrollBarEnabled = false
            addView(row)
        }

        row.addView(keyButton("ESC") { termView.sendEscape() })
        ctrlButton = keyButton("CTRL") {
            termView.ctrlArmed = !termView.ctrlArmed
            if (termView.ctrlArmed) termView.altArmed = false
            refreshModifierButtons()
        }
        row.addView(ctrlButton)
        altButton = keyButton("ALT") {
            termView.altArmed = !termView.altArmed
            if (termView.altArmed) termView.ctrlArmed = false
            refreshModifierButtons()
        }
        row.addView(altButton)
        row.addView(keyButton("TAB") { termView.sendTab() })
        row.addView(keyButton("/") { typeText("/") })
        row.addView(keyButton("-") { typeText("-") })
        row.addView(keyButton("↑") { termView.sendArrowUp() })
        row.addView(keyButton("↓") { termView.sendArrowDown() })
        row.addView(keyButton("←") { termView.sendArrowLeft() })
        row.addView(keyButton("→") { termView.sendArrowRight() })
        row.addView(keyButton("HOME") { termView.sendSpecialKey("\u001B[H") })
        row.addView(keyButton("END") { termView.sendSpecialKey("\u001B[F") })
        row.addView(keyButton("PGUP") { termView.sendSpecialKey("\u001B[5~") })
        row.addView(keyButton("PGDN") { termView.sendSpecialKey("\u001B[6~") })
        return scroll
    }

    private fun typeText(s: String) {
        writeToPty(s.toByteArray(Charsets.UTF_8))
        termView.requestFocus()
    }

    private fun refreshModifierButtons() {
        if (!::ctrlButton.isInitialized) return
        val armedFill = Color.rgb(0x1F, 0x6F, 0xEB)
        val idleFill = Color.rgb(0x21, 0x26, 0x2D)
        ctrlButton.background = roundedBg(
            if (termView.ctrlArmed) armedFill else idleFill,
            Color.rgb(0x30, 0x36, 0x3D)
        )
        altButton.background = roundedBg(
            if (termView.altArmed) armedFill else idleFill,
            Color.rgb(0x30, 0x36, 0x3D)
        )
    }

    // ------------------------------------------------------------------
    // PTY session
    // ------------------------------------------------------------------

    /** Wrap a raw fd in a [FileDescriptor] (the standard reflection trick). */
    private fun fileDescriptorOf(rawFd: Int): FileDescriptor {
        val fd = FileDescriptor()
        val field = FileDescriptor::class.java.getDeclaredField("descriptor")
        field.isAccessible = true
        field.setInt(fd, rawFd)
        return fd
    }

    private fun startSession() {
        val runtime = RuntimeManager(this)
        val rootfs = RootfsInstaller.rootfsDir(filesDir)
        val argv = runtime.buildProotCommand(rootfs, listOf("/bin/bash", "-l"))

        val rows = if (termView.gridRows > 0) termView.gridRows else 24
        val cols = if (termView.gridCols > 0) termView.gridCols else 80

        val env = HashMap(System.getenv())
        env.putAll(runtime.prootEnv())
        env["TERM"] = "xterm-256color"
        env["COLUMNS"] = cols.toString()
        env["LINES"] = rows.toString()
        val envp = env.entries.map { "${it.key}=${it.value}" }.toTypedArray()

        val result = try {
            NativeBridge.nativeCreatePtySubprocess(
                argv[0], argv.toTypedArray(), envp, filesDir.absolutePath, rows, cols
            )
        } catch (e: Exception) {
            feedNotice("Failed to start PRoot: ${e.message}")
            return
        }
        if (result.size < 2 || result[0] < 0) {
            feedNotice("Failed to start PRoot (PTY spawn failed).")
            return
        }
        masterFd = result[0]
        childPid = result[1]
        sessionAlive = true

        val jfd = fileDescriptorOf(masterFd)
        ptyIn = FileInputStream(jfd)
        ptyOut = FileOutputStream(jfd)

        feedNotice("ANLR terminal — Debian via PRoot (rootless, no root needed).\r\n")

        thread(name = "anlr-pty-reader") { readerLoop() }
    }

    private fun readerLoop() {
        val input = ptyIn ?: return
        val buf = ByteArray(8192)
        try {
            while (!destroyed) {
                val n = input.read(buf)
                if (n < 0) break
                if (n == 0) continue
                emulator.feed(buf, 0, n)
                runOnUiThread { if (!destroyed) termView.invalidate() }
            }
        } catch (e: IOException) {
            // fd closed during teardown — normal.
        }
        val code = reapChild()
        sessionAlive = false
        if (!destroyed) {
            feedNotice("\r\n[process exited: $code — tap Close]\r\n")
            runOnUiThread { if (!destroyed) termView.invalidate() }
        }
    }

    private fun reapChild(): Int {
        val pid = childPid
        if (pid <= 0) return -1
        return try {
            NativeBridge.nativeWaitFor(pid)
        } catch (e: Exception) {
            -1
        }
    }

    private fun feedNotice(text: String) {
        emulator.feed(text.toByteArray(Charsets.UTF_8))
    }

    private fun writeToPty(bytes: ByteArray) {
        if (!sessionAlive) return
        val out = ptyOut ?: return
        synchronized(writeLock) {
            try {
                out.write(bytes)
                out.flush()
            } catch (e: IOException) {
                // Guest gone; reader thread will surface the exit.
            }
        }
    }

    override fun onDestroy() {
        destroyed = true
        sessionAlive = false
        // Kill the guest (whole session hangs off this pid via PRoot),
        // then close the master so the reader thread unblocks, then
        // reap on a side thread so onDestroy never blocks the UI.
        val pid = childPid
        val fd = masterFd
        if (pid > 0) {
            try {
                Os.kill(pid, 9)
            } catch (e: Exception) {
                // already dead
            }
        }
        if (fd >= 0) {
            try {
                NativeBridge.nativeCloseFd(fd)
            } catch (e: Exception) {
                // ignore
            }
        }
        try { ptyIn?.close() } catch (e: Exception) { /* ignore */ }
        try { ptyOut?.close() } catch (e: Exception) { /* ignore */ }
        if (pid > 0) {
            thread(name = "anlr-pty-reaper") {
                try {
                    NativeBridge.nativeWaitFor(pid)
                } catch (e: Exception) {
                    // ignore
                }
            }
        }
        super.onDestroy()
    }
}
