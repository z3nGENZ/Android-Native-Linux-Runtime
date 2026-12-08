//! Host system information helpers.

/// Map a Rust `std::env::consts::ARCH` value to the Debian architecture
/// name used by dpkg/apt and by mmdebstrap.
pub fn debian_arch(rust_arch: &str) -> String {
    match rust_arch {
        "x86_64" => "amd64".to_string(),
        "aarch64" => "arm64".to_string(),
        "arm" => "armhf".to_string(),
        "x86" => "i386".to_string(),
        other => other.to_string(),
    }
}

/// Debian architecture name of the machine this code is running on.
/// On an Android phone this is `"arm64"`; on the Rex build host it is
/// `"amd64"`.
pub fn host_arch() -> String {
    debian_arch(std::env::consts::ARCH)
}

/// Running kernel version string, e.g. `"6.12.118+deb13-amd64"`.
/// Returns `"unknown"` when `/proc` is not readable (never panics).
pub fn kernel_version() -> String {
    match std::fs::read_to_string("/proc/sys/kernel/osrelease") {
        Ok(s) => {
            let trimmed = s.trim();
            if trimmed.is_empty() {
                "unknown".to_string()
            } else {
                trimmed.to_string()
            }
        }
        Err(_) => "unknown".to_string(),
    }
}
