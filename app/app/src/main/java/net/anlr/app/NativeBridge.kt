package net.anlr.app

/**
 * JNI bridge to `libanlrjni.so` (see `native/jni_bridge.c` in the repo).
 *
 * The native symbols follow the JNI naming convention for this object:
 * `Java_net_anlr_app_NativeBridge_<method>`.
 */
object NativeBridge {

    init {
        System.loadLibrary("anlrjni")
    }

    /** Runtime version reported by the native layer, e.g. "0.1.0". */
    external fun nativeVersion(): String

    /**
     * Fast, side-effect-free root heuristic (su binary present or uid 0).
     * The authoritative check lives in the Rust runtime (`su -c id`);
     * this is only for mode preselection in the UI.
     */
    external fun isRootAvailable(): Boolean

    /**
     * Build the rootless (PRoot) launch argv for [command] inside
     * [rootfs] with guest working directory [workdir].
     */
    external fun buildProotArgv(
        rootfs: String,
        workdir: String,
        command: Array<String>
    ): Array<String>

    /**
     * Spawn [cmd] attached to a fresh pseudo-terminal (v0.3 real
     * terminal). Returns intArrayOf(masterFd, pid), or [-1, -1].
     * The caller owns the master fd: read guest output from it, write
     * keystrokes to it, resize with [nativeSetPtyWindowSize], reap
     * with [nativeWaitFor], close with [nativeCloseFd].
     */
    external fun nativeCreatePtySubprocess(
        cmd: String,
        argv: Array<String>,
        envp: Array<String>,
        cwd: String?,
        rows: Int,
        cols: Int
    ): IntArray

    /** Resize a PTY (TIOCSWINSZ) — call when the terminal view changes size. */
    external fun nativeSetPtyWindowSize(fd: Int, rows: Int, cols: Int)

    /** Blocking waitpid; returns the exit code (128+signal if killed). */
    external fun nativeWaitFor(pid: Int): Int

    /** Close a raw fd obtained from the native layer. */
    external fun nativeCloseFd(fd: Int)
}
