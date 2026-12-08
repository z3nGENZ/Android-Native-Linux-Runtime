# Android-Native-Linux-Runtime (ANLR)

Run a **Debian ARM64 userspace directly on Android** — a real shell,
`apt`, Python and GCC inside a Debian rootfs, on a stock phone.

**Status: v0.1 scaffold.** The Rust core (rootfs handling, PRoot launch
planning, rooted chroot path, session registry, DNS, storage bridge)
builds and is tested. The Android app and JNI bridge are complete
skeletons that need the Android SDK/NDK to compile. The Debian rootfs
is built by a script, not committed.

## Architecture

```
Android Application
       |
       v
Runtime Manager (Kotlin)
       |
       v
Native Runtime (Rust/C)
       |
       +---- Process Manager
       +---- Filesystem Bridge
       +---- Syscall Layer
       +---- Network Bridge
       |
       v
Debian ARM64 RootFS
       |
       v
APT / Bash / Python / GCC
```

## Rootless vs rooted — the honest version

Stock Android does **not** give ordinary apps unrestricted access to
Linux namespaces, mounts or container privileges. There is no way for
an unprivileged app to create a real container. So:

* **Rootless mode (baseline) uses PRoot** — a ptrace-based syscall
  interposer, the same approach as Termux's PRoot and proot-distro.
  The guest runs as an ordinary app process; PRoot rewrites filesystem
  syscalls so the Debian rootfs appears as `/`. This is a practical
  **compatibility layer, not a native container**: expect ptrace
  overhead and the occasional syscall quirk.
* **Rooted mode** skips PRoot: with `su`, ANLR bind-mounts
  `/dev`, `/proc`, `/sys` into the rootfs and `chroot`s into it. That
  *is* close to a native container — faster and more faithful — at the
  cost of requiring root and the risks that come with uid 0.

ANLR detects root at startup (`su -c id`) and picks the mode
automatically; both paths are first-class in the code
(`runtime/src/proot.rs`, `runtime/src/rooted.rs`).

## Features

* Debian ARM64 rootfs (trixie by default), built with mmdebstrap
* `apt` package management inside the guest
* Process & filesystem management (host-side `/proc` view of guests)
* Android storage bridge (`/storage/emulated/0` → `/mnt/android`, …)
* Networking shared with the host + managed guest DNS (`resolv.conf`)
* Terminal session manager (persistent JSONL registry)
* Rootless and rooted execution modes
* Optional graphical apps — roadmap (X11 / VNC), see docs

## Repository layout

```
runtime/    Rust core library (anlr-runtime) — std-only, offline build
cli/        Rust CLI (anlr) — drives the runtime on dev machines & device
rootfs/     build-rootfs.sh (mmdebstrap) + notes
app/        Android app skeleton (Kotlin, Gradle, SDK 34 / minSdk 26)
native/     C JNI bridge + CMake (NDK)
docs/       Architecture and rootfs lifecycle
configs/    Example configuration
```

## Building

Rust core + CLI (any Linux host):

```bash
cargo build
cargo test
cargo run -p anlr-cli -- doctor
```

Debian rootfs (produces `rootfs/debian-arm64.tar` + `manifest.json`):

```bash
sudo apt-get install mmdebstrap qemu-user-static
./rootfs/build-rootfs.sh
cargo run -p anlr-cli -- rootfs install rootfs/debian-arm64.tar /tmp/debian
cargo run -p anlr-cli -- run --rootfs /tmp/debian -- /bin/bash -l
# on an x86_64 host add --qemu to run the arm64 tree under qemu-aarch64
```

Android app: open `app/` in Android Studio (SDK 34, NDK r25+). The
Gradle build compiles `native/jni_bridge.c` via CMake.

## References

* Termux PRoot — https://github.com/termux/proot
* proot-distro — https://github.com/termux/proot-distro
* PRoot — https://proot-me.github.io/

## License

MIT — see `LICENSE`.
