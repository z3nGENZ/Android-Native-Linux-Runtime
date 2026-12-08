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
#include <fcntl.h>
#include <pty.h>
#include <signal.h>
#include <sys/ioctl.h>
#include <sys/types.h>
#include <sys/wait.h>
#include <termios.h>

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

/*
 * ---- PTY subprocess support (v0.3, real terminal) ----
 *
 * The line-based ProcessBuilder terminal of v0.2 is replaced by a true
 * pseudo-terminal, Termux-style: openpty() gives a master/slave pair,
 * the child gets the slave as its controlling terminal (setsid +
 * TIOCSCTTY), and the app reads/writes the master fd. This is what
 * makes interactive programs (vim, top, htop, apt prompts, bash job
 * control) work.
 *
 * nativeCreatePtySubprocess(cmd, argv, envp, cwd, rows, cols)
 *     : IntArray  -> [masterFd, pid]   (or [-1, -1] on failure)
 */
JNIEXPORT jintArray JNICALL
Java_net_anlr_app_NativeBridge_nativeCreatePtySubprocess(JNIEnv *env, jobject thiz,
                                                         jstring cmd,
                                                         jobjectArray argv,
                                                         jobjectArray envp,
                                                         jstring cwd,
                                                         jint rows, jint cols) {
    (void)thiz;
    jintArray result = (*env)->NewIntArray(env, 2);
    jint fail[2] = {-1, -1};
    if (result == NULL) return NULL;

    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)(rows > 0 ? rows : 24);
    ws.ws_col = (unsigned short)(cols > 0 ? cols : 80);

    int master = -1, slave = -1;
    if (openpty(&master, &slave, NULL, NULL, &ws) != 0) {
        (*env)->SetIntArrayRegion(env, result, 0, 2, fail);
        return result;
    }

    const char *cmd_c = (*env)->GetStringUTFChars(env, cmd, NULL);
    const char *cwd_c = (cwd != NULL) ? (*env)->GetStringUTFChars(env, cwd, NULL) : NULL;

    /* Convert argv/envp to C arrays BEFORE fork (JNI calls in the child
     * after fork are not safe). */
    jsize argc = (*env)->GetArrayLength(env, argv);
    char **cargv = calloc((size_t)argc + 1, sizeof(char *));
    for (jsize i = 0; i < argc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, argv, i);
        const char *cs = (*env)->GetStringUTFChars(env, s, NULL);
        cargv[i] = strdup(cs);
        (*env)->ReleaseStringUTFChars(env, s, cs);
        (*env)->DeleteLocalRef(env, s);
    }
    cargv[argc] = NULL;

    jsize envc = (envp != NULL) ? (*env)->GetArrayLength(env, envp) : 0;
    char **cenvp = calloc((size_t)envc + 1, sizeof(char *));
    for (jsize i = 0; i < envc; i++) {
        jstring s = (jstring)(*env)->GetObjectArrayElement(env, envp, i);
        const char *cs = (*env)->GetStringUTFChars(env, s, NULL);
        cenvp[i] = strdup(cs);
        (*env)->ReleaseStringUTFChars(env, s, cs);
        (*env)->DeleteLocalRef(env, s);
    }
    cenvp[envc] = NULL;

    pid_t pid = fork();
    if (pid == 0) {
        /* Child: new session, slave becomes controlling terminal. */
        close(master);
        setsid();
        ioctl(slave, TIOCSCTTY, 0);
        dup2(slave, STDIN_FILENO);
        dup2(slave, STDOUT_FILENO);
        dup2(slave, STDERR_FILENO);
        if (slave > STDERR_FILENO) close(slave);
        if (cwd_c != NULL) chdir(cwd_c);
        /* Close every other inherited fd so the guest doesn't hold
         * app sockets/files open. */
        for (int fd = 3; fd < 256; fd++) close(fd);
        signal(SIGPIPE, SIG_DFL);
        execve(cmd_c, cargv, cenvp);
        _exit(127);
    }

    close(slave);
    for (jsize i = 0; i < argc; i++) free(cargv[i]);
    free(cargv);
    for (jsize i = 0; i < envc; i++) free(cenvp[i]);
    free(cenvp);
    if (cmd_c != NULL) (*env)->ReleaseStringUTFChars(env, cmd, cmd_c);
    if (cwd_c != NULL) (*env)->ReleaseStringUTFChars(env, cwd, cwd_c);

    if (pid < 0) {
        close(master);
        (*env)->SetIntArrayRegion(env, result, 0, 2, fail);
        return result;
    }
    jint ok[2] = {master, (jint)pid};
    (*env)->SetIntArrayRegion(env, result, 0, 2, ok);
    return result;
}

/* nativeSetPtyWindowSize(fd, rows, cols) */
JNIEXPORT void JNICALL
Java_net_anlr_app_NativeBridge_nativeSetPtyWindowSize(JNIEnv *env, jobject thiz,
                                                      jint fd, jint rows, jint cols) {
    (void)env;
    (void)thiz;
    struct winsize ws;
    memset(&ws, 0, sizeof(ws));
    ws.ws_row = (unsigned short)rows;
    ws.ws_col = (unsigned short)cols;
    ioctl((int)fd, TIOCSWINSZ, &ws);
}

/* nativeWaitFor(pid): Int — blocking waitpid, returns exit status
 * (exit code, or 128+signal when killed). */
JNIEXPORT jint JNICALL
Java_net_anlr_app_NativeBridge_nativeWaitFor(JNIEnv *env, jobject thiz, jint pid) {
    (void)env;
    (void)thiz;
    int status = 0;
    while (waitpid((pid_t)pid, &status, 0) < 0) {
        /* retry on EINTR */
    }
    if (WIFEXITED(status)) return WEXITSTATUS(status);
    if (WIFSIGNALED(status)) return 128 + WTERMSIG(status);
    return -1;
}

/* nativeCloseFd(fd) */
JNIEXPORT void JNICALL
Java_net_anlr_app_NativeBridge_nativeCloseFd(JNIEnv *env, jobject thiz, jint fd) {
    (void)env;
    (void)thiz;
    if (fd >= 0) close((int)fd);
}
