//! Networking / DNS support for the Debian guest.
//!
//! The guest shares the Android host's network (PRoot does not create a
//! network namespace in rootless mode, and the rooted chroot path does not
//! either unless explicitly configured). The one piece of configuration
//! the guest does need is DNS: a valid `/etc/resolv.conf` inside the
//! rootfs, otherwise `apt` cannot resolve archive hosts.

use std::io;
use std::path::{Path, PathBuf};

/// Default upstream DNS servers used when Android's own resolvers cannot
/// be discovered from inside the app sandbox.
pub fn default_dns() -> Vec<String> {
    vec!["1.1.1.1".to_string(), "8.8.8.8".to_string()]
}

/// Render the contents of an `/etc/resolv.conf` for the given servers.
pub fn render_resolv_conf(servers: &[String]) -> String {
    let mut out = String::from("# Managed by anlr-runtime (Android-Native-Linux-Runtime)\n");
    for server in servers {
        out.push_str("nameserver ");
        out.push_str(server);
        out.push('\n');
    }
    out.push_str("options edns0\n");
    out
}

/// Write `etc/resolv.conf` inside `rootfs` using `servers`.
pub fn write_resolv_conf_with(rootfs: &Path, servers: &[String]) -> io::Result<PathBuf> {
    let etc = rootfs.join("etc");
    std::fs::create_dir_all(&etc)?;
    let target = etc.join("resolv.conf");
    std::fs::write(&target, render_resolv_conf(servers))?;
    Ok(target)
}

/// Write `etc/resolv.conf` inside `rootfs` using [`default_dns`].
pub fn write_resolv_conf(rootfs: &Path) -> io::Result<PathBuf> {
    write_resolv_conf_with(rootfs, &default_dns())
}
