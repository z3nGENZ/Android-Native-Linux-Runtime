//! Debian root filesystem handling: manifest, verification, install.
//!
//! A rootfs on disk is a plain directory (the extracted Debian tree).
//! ANLR keeps a small hand-rolled JSON manifest (`manifest.json` in the
//! root of the tree) describing it, so no serde dependency is needed.

use std::io;
use std::path::{Path, PathBuf};
use std::process::Command;

/// A Debian root filesystem known to ANLR.
#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Rootfs {
    /// Short name, e.g. `"debian"`.
    pub name: String,
    /// Directory holding the extracted tree.
    pub path: PathBuf,
    /// Debian architecture, e.g. `"arm64"`.
    pub arch: String,
    /// Debian suite, e.g. `"trixie"`.
    pub suite: String,
}

impl Rootfs {
    pub fn new(name: &str, path: PathBuf, arch: &str, suite: &str) -> Self {
        Rootfs {
            name: name.to_string(),
            path,
            arch: arch.to_string(),
            suite: suite.to_string(),
        }
    }

    /// Location of this rootfs's manifest file.
    pub fn manifest_path(&self) -> PathBuf {
        self.path.join("manifest.json")
    }

    /// Serialize this rootfs to its manifest JSON (single line).
    pub fn to_manifest_json(&self) -> String {
        format!(
            "{{\"name\":\"{}\",\"path\":\"{}\",\"arch\":\"{}\",\"suite\":\"{}\"}}",
            json_escape(&self.name),
            json_escape(&self.path.to_string_lossy()),
            json_escape(&self.arch),
            json_escape(&self.suite),
        )
    }

    /// Write `manifest.json` into the rootfs directory.
    pub fn write_manifest(&self) -> io::Result<PathBuf> {
        std::fs::create_dir_all(&self.path)?;
        let target = self.manifest_path();
        std::fs::write(&target, format!("{}\n", self.to_manifest_json()))?;
        Ok(target)
    }

    /// Remove the whole rootfs directory tree.
    pub fn remove(&self) -> io::Result<()> {
        if self.path.exists() {
            std::fs::remove_dir_all(&self.path)?;
        }
        Ok(())
    }
}

/// Read a rootfs manifest previously written by [`Rootfs::write_manifest`]
/// (or by `rootfs/build-rootfs.sh`) from the manifest file at `path`.
pub fn read_manifest(path: &Path) -> io::Result<Rootfs> {
    let text = std::fs::read_to_string(path)?;
    parse_manifest(&text).ok_or_else(|| {
        io::Error::new(
            io::ErrorKind::InvalidData,
            format!("could not parse rootfs manifest {}", path.display()),
        )
    })
}

/// Parse manifest JSON text into a [`Rootfs`].
pub fn parse_manifest(text: &str) -> Option<Rootfs> {
    Some(Rootfs {
        name: json_string(text, "name")?,
        path: PathBuf::from(json_string(text, "path")?),
        arch: json_string(text, "arch")?,
        suite: json_string(text, "suite")?,
    })
}

/// Verify that `dir` looks like a Debian rootfs.
///
/// Checks that `etc/os-release` exists and returns the `PRETTY_NAME`
/// from it (e.g. `"Debian GNU/Linux 13 (trixie)"`).
pub fn verify(dir: &Path) -> io::Result<String> {
    let os_release_path = dir.join("etc").join("os-release");
    let os_release = std::fs::read_to_string(&os_release_path).map_err(|e| {
        io::Error::new(
            e.kind(),
            format!(
                "{} does not look like a Debian rootfs: cannot read {} ({})",
                dir.display(),
                os_release_path.display(),
                e
            ),
        )
    })?;
    for line in os_release.lines() {
        if let Some(rest) = line.strip_prefix("PRETTY_NAME=") {
            return Ok(rest.trim().trim_matches('"').to_string());
        }
    }
    Ok("Debian (PRETTY_NAME not found in os-release)".to_string())
}

/// Install a rootfs by extracting `tarball` into `dest` with the system
/// `tar`. Arguments are passed as an explicit argv (never via a shell),
/// so paths containing spaces or shell metacharacters are safe.
pub fn install_from_tarball(tarball: &Path, dest: &Path) -> io::Result<()> {
    std::fs::create_dir_all(dest)?;
    // Device nodes under ./dev are excluded: an unprivileged user cannot
    // mknod them, and at runtime PRoot binds the host /dev over this
    // directory anyway (the same approach proot-distro uses).
    let status = Command::new("tar")
        .arg("-xf")
        .arg(tarball)
        .arg("-C")
        .arg(dest)
        .arg("--exclude=./dev/*")
        .arg("--exclude=dev/*")
        .status()?;
    if status.success() {
        Ok(())
    } else {
        Err(io::Error::new(
            io::ErrorKind::Other,
            format!(
                "tar failed to extract {} into {} (status {})",
                tarball.display(),
                dest.display(),
                status
            ),
        ))
    }
}

/// Escape a string for inclusion in our simple JSON output.
pub fn json_escape(s: &str) -> String {
    let mut out = String::with_capacity(s.len());
    for c in s.chars() {
        match c {
            '"' => out.push_str("\\\""),
            '\\' => out.push_str("\\\\"),
            '\n' => out.push_str("\\n"),
            '\r' => out.push_str("\\r"),
            '\t' => out.push_str("\\t"),
            c if (c as u32) < 0x20 => out.push_str(&format!("\\u{:04x}", c as u32)),
            c => out.push(c),
        }
    }
    out
}

/// Extract a `"key": "value"` string field from flat JSON text produced
/// by [`json_escape`]-compatible writers. Returns `None` if absent.
/// This is deliberately small: it only has to read our own manifests.
pub fn json_string(text: &str, key: &str) -> Option<String> {
    let needle = format!("\"{}\"", key);
    let key_at = text.find(&needle)?;
    let rest = &text[key_at + needle.len()..];
    let colon = rest.find(':')?;
    let rest = rest[colon + 1..].trim_start();
    let rest = rest.strip_prefix('"')?;
    let mut out = String::new();
    let mut chars = rest.chars();
    loop {
        match chars.next()? {
            '"' => return Some(out),
            '\\' => match chars.next()? {
                '"' => out.push('"'),
                '\\' => out.push('\\'),
                'n' => out.push('\n'),
                'r' => out.push('\r'),
                't' => out.push('\t'),
                '/' => out.push('/'),
                'u' => {
                    let hex: String = chars.by_ref().take(4).collect();
                    if hex.len() != 4 {
                        return None;
                    }
                    let code = u32::from_str_radix(&hex, 16).ok()?;
                    out.push(char::from_u32(code)?);
                }
                _ => return None,
            },
            c => out.push(c),
        }
    }
}
