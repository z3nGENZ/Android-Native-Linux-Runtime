//! Host-side process management.
//!
//! Guest processes are ordinary host processes (children of `proot` or
//! of the rooted `chroot`), so from the host they can be found in
//! `/proc`: a guest process's command line references the rootfs path
//! (the `proot -R <rootfs>` argv, or the rootfs paths in the rooted
//! mount/chroot script).

use std::io;
use std::path::Path;
use std::process::Command;

/// One host process belonging to a rootfs guest.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct ProcInfo {
    pub pid: u32,
    /// Command line with NUL separators replaced by spaces.
    pub cmdline: String,
}

/// List host processes whose command line mentions `rootfs` — the
/// host-side view of everything running "inside" that guest.
pub fn list_processes(rootfs: &Path) -> Vec<ProcInfo> {
    let needle = rootfs.to_string_lossy().to_string();
    let mut out = Vec::new();
    let entries = match std::fs::read_dir("/proc") {
        Ok(e) => e,
        Err(_) => return out,
    };
    for entry in entries.flatten() {
        let name = entry.file_name();
        let name = match name.to_str() {
            Some(n) => n,
            None => continue,
        };
        let pid: u32 = match name.parse() {
            Ok(p) => p,
            Err(_) => continue,
        };
        let raw = match std::fs::read(entry.path().join("cmdline")) {
            Ok(r) => r,
            Err(_) => continue,
        };
        let cmdline = String::from_utf8_lossy(&raw)
            .replace('\0', " ")
            .trim()
            .to_string();
        if !cmdline.is_empty() && cmdline.contains(&needle) {
            out.push(ProcInfo { pid, cmdline });
        }
    }
    out.sort_by_key(|p| p.pid);
    out
}

/// Send SIGTERM to `pid` using the `kill` command (explicit argv).
pub fn kill(pid: u32) -> io::Result<()> {
    let status = Command::new("kill")
        .arg("-TERM")
        .arg(pid.to_string())
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::Other,
            format!("kill -TERM {} failed (status {})", pid, status),
        ))
    }
}
