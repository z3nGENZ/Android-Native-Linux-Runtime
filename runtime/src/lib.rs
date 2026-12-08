//! anlr-runtime: core library for Android-Native-Linux-Runtime (ANLR).
//!
//! ANLR runs a Debian ARM64 userspace on Android. Two execution modes:
//!
//! * **Rootless (baseline):** PRoot, a ptrace-based compatibility layer.
//!   This is *not* a native container — stock Android gives ordinary apps
//!   no namespace, mount or cgroup privileges, so PRoot interposes on
//!   syscalls in userspace instead. It is the same practical approach as
//!   Termux's PRoot / proot-distro.
//! * **Rooted:** on devices with root, a direct chroot (with real bind
//!   mounts) is used, which is faster and closer to a native container.
//!
//! Everything in this crate is `std`-only so it builds offline and can be
//! cross-compiled for `aarch64-linux-android` with the NDK toolchain.

pub mod network;
pub mod process;
pub mod proot;
pub mod rooted;
pub mod rootfs;
pub mod session;
pub mod storage;
pub mod sysinfo;

/// Crate / runtime version, mirrored by the Android app and the JNI bridge.
pub const VERSION: &str = "0.1.0";
