package net.anlr.app

import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedWriter
import java.io.OutputStreamWriter
import kotlin.concurrent.thread

/**
 * Terminal screen: an interactive Debian shell running rootless
 * through the bundled PRoot.
 *
 * This is a line-based terminal: the guest process gets pipes, not a
 * PTY, so full-screen programs (vim, top, ncurses) won't render
 * correctly yet — a real PTY (via the native layer) is on the roadmap.
 * Line-oriented work — bash, apt, python, gcc — works fine.
 */
class TerminalActivity : Activity() {

    private var process: Process? = null

    @Volatile
    private var writer: BufferedWriter? = null

    private lateinit var tvOutput: TextView
    private lateinit var svOutput: ScrollView
    private lateinit var etInput: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_terminal)

        tvOutput = findViewById(R.id.tvOutput)
        svOutput = findViewById(R.id.svOutput)
        etInput = findViewById(R.id.etInput)

        if (!RootfsInstaller.isInstalled(filesDir)) {
            Toast.makeText(this, "Debian is not installed yet", Toast.LENGTH_LONG).show()
            finish()
            return
        }

        findViewById<Button>(R.id.btnClose).setOnClickListener { finish() }
        findViewById<Button>(R.id.btnSend).setOnClickListener { sendInput() }
        etInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_SEND) {
                sendInput()
                true
            } else {
                false
            }
        }

        startShell()
    }

    private fun startShell() {
        val runtime = RuntimeManager(this)
        val rootfs = RootfsInstaller.rootfsDir(filesDir)
        val builder = ProcessBuilder(
            runtime.buildProotCommand(rootfs, listOf("/bin/bash", "-l"))
        )
        builder.redirectErrorStream(true)
        builder.environment().putAll(runtime.prootEnv())
        builder.directory(filesDir)

        val proc = try {
            builder.start()
        } catch (e: Exception) {
            appendOutput("Failed to start PRoot: ${e.message}\n")
            return
        }
        process = proc
        writer = BufferedWriter(OutputStreamWriter(proc.outputStream))

        appendOutput("ANLR terminal — Debian via PRoot (rootless, no root needed).\n")
        appendOutput("Try:  apt update  •  python3  •  ls /mnt/android\n\n")

        thread(name = "anlr-term-reader") {
            val reader = proc.inputStream.bufferedReader()
            val buf = CharArray(4096)
            try {
                while (true) {
                    val n = reader.read(buf)
                    if (n < 0) break
                    val text = String(buf, 0, n)
                    runOnUiThread { appendOutput(text) }
                }
            } catch (e: Exception) {
                // stream closed because the process was destroyed
            }
            val code = try {
                proc.waitFor()
            } catch (e: Exception) {
                -1
            }
            runOnUiThread { appendOutput("\n[process exited: $code — tap Close]\n") }
        }
    }

    private fun appendOutput(text: String) {
        tvOutput.append(text)
        // Keep the buffer bounded so a chatty command can't OOM the UI.
        val current = tvOutput.text
        if (current.length > 300_000) {
            tvOutput.text = current.subSequence(current.length - 200_000, current.length)
        }
        svOutput.post { svOutput.fullScroll(View.FOCUS_DOWN) }
    }

    private fun sendInput() {
        val line = etInput.text.toString()
        etInput.text.clear()
        val w = writer ?: return
        thread(name = "anlr-term-writer") {
            try {
                w.write(line)
                w.write("\n")
                w.flush()
            } catch (e: Exception) {
                // process already gone
            }
        }
    }

    override fun onDestroy() {
        try {
            writer?.close()
        } catch (e: Exception) {
            // already closed
        }
        process?.destroy()
        super.onDestroy()
    }
}
