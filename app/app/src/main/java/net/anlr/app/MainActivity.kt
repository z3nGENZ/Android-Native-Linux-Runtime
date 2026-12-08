package net.anlr.app

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Main screen (scaffold): rootfs status, execution mode, the session
 * list, and a button to open a new terminal session. The real terminal
 * emulator view replaces the plain text output in a later milestone.
 */
class MainActivity : Activity() {

    private lateinit var runtime: RuntimeManager
    private lateinit var statusView: TextView
    private lateinit var sessionsView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runtime = RuntimeManager(this)

        statusView = TextView(this)
        sessionsView = TextView(this)
        val newSessionButton = Button(this).apply {
            text = "New terminal session"
            setOnClickListener {
                if (!runtime.isRootfsInstalled()) {
                    runtime.installRootfsFromAssets()
                }
                if (runtime.isRootfsInstalled()) {
                    runtime.startSession()
                }
                refresh()
            }
        }

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(statusView)
            addView(newSessionButton)
            addView(sessionsView)
        }
        setContentView(ScrollView(this).apply { addView(layout) })
        refresh()
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    private fun refresh() {
        statusView.text = buildString {
            appendLine("ANLR — Debian on Android")
            appendLine("Native runtime: v${NativeBridge.nativeVersion()}")
            appendLine(runtime.rootfsStatus())
            appendLine("Mode: ${runtime.chooseMode().name.lowercase()}" +
                if (runtime.chooseMode() == RuntimeManager.Mode.ROOTLESS)
                    " (PRoot compatibility layer)" else " (direct chroot)")
        }
        val sessions = runtime.sessions()
        sessionsView.text = if (sessions.isEmpty()) {
            "No sessions yet."
        } else {
            sessions.joinToString("\n") { s ->
                "${s.id}  ${s.name}  [${s.mode.name.lowercase()}]  " +
                    if (s.alive) "running" else "stopped"
            }
        }
    }
}
