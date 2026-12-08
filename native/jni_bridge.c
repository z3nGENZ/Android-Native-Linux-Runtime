/*
 * JNI bridge between the Kotlin app (net.anlr.app.NativeBridge) and the
 * native runtime. Intentionally thin: version reporting, root probing
 * and PRoot argv construction. The full runtime lives in the Rust
 * anlr-runtime crate.
 *
 * Function names follow the JNI convention for Kotlin `object`
 * declarations: the Kotlin class is net.anlr.app.NativeBridge, so the
 * symbols are Java_net_anlr_app_NativeBridge_<method>.
 */

#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

#define ANLR_VERSION "0.1.0"

/* nativeVersion(): String */
JNIEXPORT jstring JNICALL
Java_net_anlr_app_NativeBridge_nativeVersion(JNIEnv *env, jobject thiz) {
    (void)thiz;
    return (*env)->NewStringUTF(env, ANLR_VERSION);
}

/*
 * isRootAvailable(): Boolean
 *
 * Cheap heuristic used to pick the execution mode at startup: root is
 * considered available when a `su` binary exists in a standard location
 * or the process already runs as uid 0. The authoritative check is the
 * Rust runtime's detect_root() (which actually runs `su -c id`); this
 * one must stay fast and side-effect free because the UI calls it.
 */
JNIEXPORT jboolean JNICALL
Java_net_anlr_app_NativeBridge_isRootAvailable(JNIEnv *env, jobject thiz) {
    (void)env;
    (void)thiz;
    if (getuid() == 0) {
        return JNI_TRUE;
    }
    if (access("/system/bin/su", X_OK) == 0 ||
        access("/system/xbin/su", X_OK) == 0 ||
        access("/sbin/su", X_OK) == 0) {
        return JNI_TRUE;
    }
    return JNI_FALSE;
}

/*
 * buildProotArgv(rootfs: String, workdir: String, command: Array<String>)
 *     : Array<String>
 *
 * Builds the rootless launch argv:
 *   proot -R <rootfs> -w <workdir> /usr/bin/env -i HOME=/root ... <command>
 * Mirrors anlr_runtime::proot::ProotPlan with default env; binds are
 * appended by the caller on the Kotlin/Rust side as the storage bridge
 * configuration evolves.
 */
JNIEXPORT jobjectArray JNICALL
Java_net_anlr_app_NativeBridge_buildProotArgv(JNIEnv *env, jobject thiz,
                                              jstring rootfs,
                                              jstring workdir,
                                              jobjectArray command) {
    (void)thiz;
    const char *rootfs_c = (*env)->GetStringUTFChars(env, rootfs, NULL);
    const char *workdir_c = (*env)->GetStringUTFChars(env, workdir, NULL);
    if (rootfs_c == NULL || workdir_c == NULL) {
        if (rootfs_c != NULL) {
            (*env)->ReleaseStringUTFChars(env, rootfs, rootfs_c);
        }
        if (workdir_c != NULL) {
            (*env)->ReleaseStringUTFChars(env, workdir, workdir_c);
        }
        return NULL;
    }

    jsize cmd_len = (command != NULL) ? (*env)->GetArrayLength(env, command) : 0;

    /* Fixed prefix: proot, -R, rootfs, -w, workdir,
     * /usr/bin/env, -i, HOME=/root, TERM=xterm-256color  -> 9 entries. */
    const jsize prefix_len = 9;
    jsize total = prefix_len + (cmd_len > 0 ? cmd_len : 2); /* default: /bin/bash -l */

    jclass string_class = (*env)->FindClass(env, "java/lang/String");
    jobjectArray out = (*env)->NewObjectArray(env, total, string_class, NULL);
    if (out == NULL) {
        (*env)->ReleaseStringUTFChars(env, rootfs, rootfs_c);
        (*env)->ReleaseStringUTFChars(env, workdir, workdir_c);
        return NULL;
    }

    jsize i = 0;
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "proot"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "-R"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, rootfs_c));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "-w"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, workdir_c));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "/usr/bin/env"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "-i"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "HOME=/root"));
    (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "TERM=xterm-256color"));

    if (cmd_len > 0) {
        for (jsize j = 0; j < cmd_len; j++) {
            jstring item = (jstring)(*env)->GetObjectArrayElement(env, command, j);
            (*env)->SetObjectArrayElement(env, out, i++, item);
            (*env)->DeleteLocalRef(env, item);
        }
    } else {
        (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "/bin/bash"));
        (*env)->SetObjectArrayElement(env, out, i++, (*env)->NewStringUTF(env, "-l"));
    }

    (*env)->ReleaseStringUTFChars(env, rootfs, rootfs_c);
    (*env)->ReleaseStringUTFChars(env, workdir, workdir_c);
    return out;
}
