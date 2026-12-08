//! Rooted execution: direct chroot.
//!
//! On a rooted device ANLR can skip PRoot entirely: bind-mount `/dev`,
//! `/proc`, `/sys` and the Android storage into the rootfs and `chroot`
//! into it. This is faster and behaves like a native container, at the
//! cost of requiring root (via `su`) and carrying the usual risks of
//! running code as uid 0.

use std::io;
use std::path::Path;
use std::process::Command;

/// Run a command and capture its stdout as text. The first element of
/// `args` is the program; the rest are its arguments. A 5-second
/// `timeout` wrapper guards against a hung `su` prompt.
fn run_capture(args: &[&str]) -> io::Result<String> {
    if args.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "empty argv"));
    }
    let output = Command::new("timeout")
        .arg("5")
        .arg(args[0])
        .args(&args[1..])
        .output()?;
    Ok(String::from_utf8_lossy(&output.stdout).to_string())
}

/// Root detection with an injectable command runner, for tests.
///
/// `runner` receives an argv (e.g. `["su", "-c", "id"]`) and returns the
/// command's stdout. Root is reported when the output contains `uid=0`.
pub fn detect_root_with(runner: &dyn Fn(&[&str]) -> io::Result<String>) -> bool {
    match runner(&["su", "-c", "id"]) {
        Ok(out) => out.contains("uid=0"),
        Err(_) => false,
    }
}

/// Is root available on this device (via `su`)?
pub fn detect_root() -> bool {
    detect_root_with(&run_capture)
}

/// Build the argv for running `command` inside `rootfs` as root.
///
/// The result is a `su -c <script>` argv vector. The script performs the
/// standard chroot preparation — proc/dev/sys mounts — then chroots and
/// runs the command with a clean environment. Mounts are only performed
/// if not already present, so repeated invocations are cheap.
///
/// If `command` is empty, a login shell is used.
pub fn chroot_argv(rootfs: &Path, command: &[String]) -> Vec<String> {
    let root = rootfs.to_string_lossy();
    let cmd = if command.is_empty() {
        "/bin/bash -l".to_string()
    } else {
        command.join(" ")
    };
    let script = format!(
        "mountpoint -q {root}/proc || mount -t proc proc {root}/proc; \
         mountpoint -q {root}/dev || mount --bind /dev {root}/dev; \
         mountpoint -q {root}/sys || mount --bind /sys {root}/sys; \
         chroot {root} /usr/bin/env -i HOME=/root TERM=xterm-256color \
         PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin {cmd}",
        root = root,
        cmd = cmd
    );
    vec!["su".to_string(), "-c".to_string(), script]
}
