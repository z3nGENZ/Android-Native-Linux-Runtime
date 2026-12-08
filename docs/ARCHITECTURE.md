# Architecture

## Components

| Component | Where | Responsibility |
| --- | --- | --- |
| Android Application | `app/` (Kotlin) | UI, terminal view, lifecycle, permissions |
| Runtime Manager | `app/.../RuntimeManager.kt` | Rootfs install, mode selection, session control from the app side |
| Native Runtime | `runtime/` (Rust), `native/` (C/JNI) | Everything below the app: process, filesystem, syscall and network layers |
| Process Manager | `runtime/src/process.rs`, `session.rs` | Guest process spawn, registry, host `/proc` view, kill |
| Filesystem Bridge | `runtime/src/storage.rs`, `proot.rs` binds | Android storage exposed inside Debian under `/mnt/android` |
| Syscall Layer | PRoot (rootless) / kernel via chroot (rooted) | The guest's view of the Linux syscall interface |
| Network Bridge | `runtime/src/network.rs` | Shared host networking + guest DNS configuration |
| Debian RootFS | `rootfs/` | The guest userspace: apt, bash, Python, GCC |

## Data flow

1. The app installs the rootfs (first run): tarball → verify sha256
   against `manifest.json` → extract into private storage →
   `rootfs verify` (`etc/os-release` check).
2. The user opens a terminal. Runtime Manager asks the native layer
   for the execution mode: root probe (`su -c id`).
3. Rootless: a `ProotPlan` is built (rootfs, workdir, storage binds,
   clean env, optional qemu on dev hosts) and turned into an argv.
   Rooted: a `su -c` script performs the mounts and chroots.
4. The process is spawned and registered as a *session*
   (JSONL registry in the state dir), so the UI, the CLI and later
   app launches all see the same sessions.
5. Guest output streams to the terminal view; guest processes remain
   visible from the host in `/proc` and are managed by pid.

## Security model

* **App sandbox first.** In rootless mode everything runs inside the
  normal Android app sandbox, as the app's uid. PRoot's "fake root"
  (`-0`) is cosmetic: the guest cannot escape the sandbox, cannot read
  other apps' data, and cannot gain real privileges. A compromised
  guest is a compromised *app*, nothing more.
* **PRoot / ptrace limits.** PRoot interposes with ptrace, so:
  performance is lower than native (syscall-heavy workloads suffer);
  some syscalls and `/proc` behaviours differ from a real container;
  seccomp/Android restrictions still apply underneath. It is a
  compatibility layer — documented as such everywhere in this repo.
* **Rooted mode risks.** Rooted mode runs the guest as real uid 0 via
  `su`. That removes the sandbox safety net: guest code can touch the
  whole device. It is opt-in by device state (root must exist), is
  clearly labelled in the UI, and should be treated like any other
  root shell.
* **Storage bridge.** Only shared storage (`/storage/emulated/0`,
  `/sdcard`, `/storage`) is bridged — never other apps' private data
  (which the sandbox forbids in rootless mode anyway).
* **Network.** The guest shares the host network; there is no NAT or
  firewall layer. Guest DNS is pinned in the rootfs `resolv.conf`.

## Roadmap

* Graphical Linux apps: X11 server / VNC bridge (e.g. Termux:X11-style)
  with a viewer activity — the "optional graphical applications" item.
* Session persistence across app restarts (reattach to live guests).
* Rust staticlib linked directly into the JNI bridge (today the C
  bridge is thin and mirrors the Rust planning code).
* Rootfs delta updates instead of full-tar replacement.
* Per-session resource limits in rooted mode (cgroups where available).
