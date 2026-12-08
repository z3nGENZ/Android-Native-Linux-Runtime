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
}
