package net.anlr.app

import android.content.Context
import java.io.File

/**
 * Runtime Manager: owns the Debian rootfs and guest sessions.
 *
 * Responsibilities (mirrors the architecture diagram):
 *  - install the Debian ARM64 rootfs from assets on first run,
 *  - choose the execution mode: rooted (direct chroot) when root is
 *    available, otherwise rootless (PRoot — a ptrace compatibility
 *    layer, *not* a native container),
 *  - start/stop terminal sessions through [SessionManager].
 *
 * The heavy lifting lives in the Rust `anlr-runtime` crate; this class
 * is the Android-side coordinator and process launcher.
 */
class RuntimeManager(private val context: Context) {

    enum class Mode { ROOTLESS, ROOTED }

    val sessionManager = SessionManager()

    /** Directory holding the extracted Debian rootfs. */
    val rootfsDir: File get() = File(context.filesDir, "rootfs/debian")

    /** Directory holding runtime state (sessions registry, logs). */
    val stateDir: File get() = File(context.filesDir, "state")

    /** Has the rootfs been installed (extracted + verified)? */
    fun isRootfsInstalled(): Boolean =
        File(rootfsDir, "etc/os-release").isFile

    /** Human-readable rootfs status for the UI, e.g. the PRETTY_NAME. */
    fun rootfsStatus(): String {
        val osRelease = File(rootfsDir, "etc/os-release")
        if (!osRelease.isFile) return "Debian rootfs: not installed"
        val pretty = osRelease.readLines()
            .firstOrNull { it.startsWith("PRETTY_NAME=") }
            ?.removePrefix("PRETTY_NAME=")
            ?.trim('"')
        return "Debian rootfs: ${pretty ?: "installed"}"
    }

    /**
     * Install the rootfs from the bundled asset `debian-arm64.tar`
     * (see assets/README.txt). Download-on-first-run builds fetch the
     * same tarball instead and verify it against manifest.json first.
     * Returns true when the rootfs is installed afterwards.
     */
    fun installRootfsFromAssets(): Boolean {
        if (isRootfsInstalled()) return true
        rootfsDir.mkdirs()
        val tarball = File(context.cacheDir, "debian-arm64.tar")
        context.assets.open("debian-arm64.tar").use { input ->
            tarball.outputStream().use { output -> input.copyTo(output) }
        }
        // Extraction shells out to tar with an explicit argv (no shell),
        // mirroring anlr_runtime::rootfs::install_from_tarball.
        val result = ProcessBuilder("tar", "-xf", tarball.absolutePath, "-C", rootfsDir.absolutePath)
            .redirectErrorStream(true)
            .start()
            .waitFor()
        return result == 0 && isRootfsInstalled()
    }

    /** Pick the execution mode for this device. */
    fun chooseMode(): Mode =
        if (NativeBridge.isRootAvailable()) Mode.ROOTED else Mode.ROOTLESS

    /**
     * Start a terminal session running [command] inside the rootfs
     * (default: an interactive login shell). Rootless sessions are
     * launched through PRoot via the JNI-built argv; rooted sessions go
     * through `su -c` with the chroot preparation script built by the
     * Rust runtime (anlr_runtime::rooted::chroot_argv).
     */
    fun startSession(
        name: String = "shell",
        command: Array<String> = arrayOf("/bin/bash", "-l")
    ): SessionManager.Session {
        check(isRootfsInstalled()) { "rootfs not installed" }
        val mode = chooseMode()
        val argv: Array<String> = when (mode) {
            Mode.ROOTLESS -> NativeBridge.buildProotArgv(
                rootfsDir.absolutePath, "/root", command
            )
            Mode.ROOTED -> arrayOf(
                "su", "-c",
                "mountpoint -q ${rootfsDir}/proc || mount -t proc proc ${rootfsDir}/proc; " +
                    "mountpoint -q ${rootfsDir}/dev || mount --bind /dev ${rootfsDir}/dev; " +
                    "mountpoint -q ${rootfsDir}/sys || mount --bind /sys ${rootfsDir}/sys; " +
                    "chroot ${rootfsDir} /usr/bin/env -i HOME=/root " +
                    "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin " +
                    command.joinToString(" ")
            )
        }
        val process = ProcessBuilder(*argv)
            .directory(rootfsDir)
            .redirectErrorStream(true)
            .start()
        return sessionManager.register(name, mode, process)
    }

    fun stopSession(id: String): Boolean = sessionManager.stop(id)

    fun sessions(): List<SessionManager.Session> = sessionManager.list()
}
