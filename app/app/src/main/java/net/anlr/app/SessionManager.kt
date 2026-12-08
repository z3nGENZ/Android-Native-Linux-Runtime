package net.anlr.app

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * Terminal session registry for the app.
 *
 * Mirrors the Rust runtime's session registry (`anlr-runtime`
 * `session.rs`, persisted as JSONL): each session has a stable id, the
 * host process running the guest shell, and a rolling output buffer the
 * terminal view renders from.
 */
class SessionManager {

    /** One terminal session. [process] is the host process handle for
     *  the guest launcher (proot or su/chroot); it is a placeholder type
     *  in this scaffold and becomes a real PTY-backed handle when the
     *  terminal emulator view lands. */
    data class Session(
        val id: String,
        val name: String,
        val mode: RuntimeManager.Mode,
        var process: Process?,
        val output: StringBuilder = StringBuilder(),
        var alive: Boolean = true
    )

    private val sessions = ConcurrentHashMap<String, Session>()
    private val counter = AtomicLong(0)

    /** Register a freshly started session and return it. */
    fun register(name: String, mode: RuntimeManager.Mode, process: Process?): Session {
        val id = "session-${counter.incrementAndGet()}"
        val session = Session(id = id, name = name, mode = mode, process = process)
        sessions[id] = session
        return session
    }

    fun get(id: String): Session? = sessions[id]

    fun list(): List<Session> = sessions.values.sortedBy { it.id }

    /** Append guest output to a session's buffer (terminal rendering). */
    fun appendOutput(id: String, text: String) {
        sessions[id]?.output?.append(text)
    }

    /** Stop a session: destroy the guest process and mark it dead. */
    fun stop(id: String): Boolean {
        val session = sessions[id] ?: return false
        session.process?.destroy()
        session.alive = false
        return true
    }

    fun remove(id: String): Boolean {
        stop(id)
        return sessions.remove(id) != null
    }
}
