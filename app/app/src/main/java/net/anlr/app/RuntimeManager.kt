package net.anlr.app

import android.content.Context
import java.io.File

/**
 * Runtime Manager: Android-side coordinator for the Debian guest.
 *
 * Responsibilities (mirrors the architecture diagram):
 *  - know where the rootfs lives (extraction itself is
 *    [RootfsInstaller]'s job),
 *  - choose the execution mode: rooted (direct chroot) when root is
 *    available, otherwise rootless (PRoot — a ptrace compatibility
 *    layer, *not* a native container),
 *  - build the PRoot launch argv + environment for terminal sessions.
 *
 * The bundled PRoot binaries ship as jniLibs (libproot.so,
 * libprootloader.so, libtalloc.so, libandroid-shmem.so); with legacy
 * packaging they are extracted into `applicationInfo.nativeLibraryDir`,
 * which is one of the few places an app may execute files from.
 */
class RuntimeManager(private val context: Context) {

    enum class Mode { ROOTLESS, ROOTED }

    /** Directory holding the extracted Debian rootfs. */
    val rootfsDir: File get() = RootfsInstaller.rootfsDir(context.filesDir)

    /** Directory holding runtime state (sessions registry, logs). */
    val stateDir: File get() = File(context.filesDir, "state")

    /** Has the rootfs been installed (extracted + verified)? */
    fun isRootfsInstalled(): Boolean = RootfsInstaller.isInstalled(context.filesDir)

    /** Human-readable rootfs status for the UI, e.g. the PRETTY_NAME. */
    fun rootfsStatus(): String {
        val info = RootfsInstaller.installedInfo(context.filesDir)
            ?: return "Debian rootfs: not installed"
        return "Debian rootfs: ${info.prettyName}"
    }

    /** Pick the execution mode for this device. */
    fun chooseMode(): Mode =
        if (NativeBridge.isRootAvailable()) Mode.ROOTED else Mode.ROOTLESS

    /** The bundled PRoot executable (extracted into nativeLibraryDir). */
    fun prootBinary(): File =
        File(context.applicationInfo.nativeLibraryDir, "libproot.so")

    /** Writable scratch dir PRoot needs (created on demand). */
    fun prootTmpDir(): File = File(context.filesDir, "tmp").apply { mkdirs() }

    /**
     * Extra environment PRoot itself needs at launch:
     *  - PROOT_LOADER: the loader binary matching libproot.so,
     *  - LD_LIBRARY_PATH: so libproot.so finds libtalloc.so /
     *    libandroid-shmem.so next to it,
     *  - PROOT_TMP_DIR: writable temp dir inside the app sandbox.
     */
    fun prootEnv(): Map<String, String> {
        val libDir = context.applicationInfo.nativeLibraryDir
        return mapOf(
            "PROOT_LOADER" to File(libDir, "libprootloader.so").absolutePath,
            "LD_LIBRARY_PATH" to libDir,
            "PROOT_TMP_DIR" to prootTmpDir().absolutePath
        )
    }

    /**
     * Build the rootless (PRoot) launch argv for [command] inside
     * [rootfsDir]:
     *
     *   proot -0 -R <rootfs> -w /root -b /dev -b /proc -b /sys
     *         -b /sdcard:/mnt/android
     *         /usr/bin/env -i HOME=/root TERM=xterm-256color PATH=…
     *         <command>
     *
     * `-0` fakes uid 0 inside the guest so dpkg/apt can work — the
     * same approach proot-distro uses; it grants no real privileges
     * on the host. The /sdcard bind is the Android storage bridge:
     * shared storage shows up in the guest as /mnt/android.
     */
    fun buildProotCommand(rootfsDir: File, command: List<String>): List<String> {
        val argv = mutableListOf(
            prootBinary().absolutePath,
            "-0",
            // NOTE: "-r" (not "-R") — the Termux proot build's -R macro
            // misbehaves on Android 16 (guest root stays "/", then the
            // loader crashes). -r + explicit binds below is the
            // proot-distro approach and is verified on-device.
            "-r", rootfsDir.absolutePath,
            "-w", "/root",
            "-b", "/dev",
            "-b", "/proc",
            "-b", "/sys",
            "-b", "/sdcard:/mnt/android",
            "/usr/bin/env", "-i",
            "HOME=/root",
            "TERM=xterm-256color",
            "PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"
        )
        argv += command
        return argv
    }
}
