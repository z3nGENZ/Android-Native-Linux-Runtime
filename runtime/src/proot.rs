//! Rootless execution via PRoot.
//!
//! PRoot is a ptrace-based syscall interposer: it runs the guest program
//! as an ordinary Android app process and rewrites path arguments so the
//! guest sees the Debian rootfs as `/`. No root, no namespaces, no mount
//! privileges are needed — which is exactly why it is the practical
//! rootless baseline on stock Android (and why it is a *compatibility
//! layer*, not a native container: there is ptrace overhead and some
//! syscalls behave differently).
//!
//! `proot -R <rootfs>` already implies the standard guest setup: it binds
//! the host's `/dev`, `/proc` and `/sys` into the guest, sets up
//! `/etc/resolv.conf`-adjacent helpers in some builds, and emulates a
//! root user (`-0`) in the Termux/proot-distro configuration. Callers add
//! their own binds (e.g. the Android storage bridge from
//! [`crate::storage`]) on top via [`ProotPlan::binds`].

use std::path::PathBuf;

/// Everything needed to launch one guest command under PRoot.
#[derive(Debug, Clone)]
pub struct ProotPlan {
    /// Directory holding the Debian rootfs.
    pub rootfs: PathBuf,
    /// Working directory *inside* the guest (default `"/root"`).
    pub workdir: String,
    /// Extra bind mounts as `(host path, guest path)` pairs.
    pub binds: Vec<(String, String)>,
    /// Environment variables for the guest as `(key, value)` pairs.
    /// They are applied with `/usr/bin/env` inside the guest so the
    /// host (Android) environment does not leak in.
    pub env: Vec<(String, String)>,
    /// Optional qemu binary (e.g. `"qemu-aarch64"`) for running an
    /// arm64 rootfs on a non-arm64 host — used on x86_64 dev machines.
    /// On a real ARM64 phone this is `None`.
    pub qemu: Option<String>,
}

impl ProotPlan {
    pub fn new(rootfs: PathBuf) -> Self {
        ProotPlan {
            rootfs,
            workdir: "/root".to_string(),
            binds: Vec::new(),
            env: vec![
                ("HOME".to_string(), "/root".to_string()),
                ("TERM".to_string(), "xterm-256color".to_string()),
                (
                    "PATH".to_string(),
                    "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin".to_string(),
                ),
            ],
            qemu: None,
        }
    }

    /// Build the full argv to execute: `proot ... /usr/bin/env K=V ... cmd`.
    ///
    /// If `command` is empty, an interactive login shell (`/bin/bash -l`)
    /// is used.
    pub fn argv(&self, command: &[String]) -> Vec<String> {
        let mut argv: Vec<String> = vec!["proot".to_string()];
        if let Some(qemu) = &self.qemu {
            argv.push("-q".to_string());
            argv.push(qemu.clone());
        }
        argv.push("-R".to_string());
        argv.push(self.rootfs.to_string_lossy().to_string());
        argv.push("-w".to_string());
        argv.push(self.workdir.clone());
        for (host, guest) in &self.binds {
            // Skip binds whose host path does not exist (e.g. Android
            // storage paths when running on a Linux host) — proot would
            // only warn about them anyway.
            if !std::path::Path::new(host).exists() {
                continue;
            }
            argv.push("-b".to_string());
            argv.push(format!("{}:{}", host, guest));
        }
        argv.push("/usr/bin/env".to_string());
        argv.push("-i".to_string());
        for (key, value) in &self.env {
            argv.push(format!("{}={}", key, value));
        }
        if command.is_empty() {
            argv.push("/bin/bash".to_string());
            argv.push("-l".to_string());
        } else {
            argv.extend(command.iter().cloned());
        }
        argv
    }
}
