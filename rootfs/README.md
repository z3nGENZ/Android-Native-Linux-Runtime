# Debian ARM64 root filesystem

This directory builds the guest root filesystem: a stock Debian tree for
`arm64`, packaged as a tar archive that the Android app extracts into
its private storage on first run.

## Building

```bash
sudo apt-get install mmdebstrap qemu-user-static   # build host deps
./build-rootfs.sh                    # -> debian-arm64.tar + manifest.json
./build-rootfs.sh --suite bookworm   # different suite
```

The script fails early with a clear message if `mmdebstrap` is missing.

## What is inside

Suite `trixie` by default, variant assembled from an explicit package
list: `bash, apt, python3, gcc, libc6-dev, iproute2, iputils-ping, curl,
ca-certificates, coreutils, procps`. That gives the guest a working
shell, package management, a compiler and basic networking tools — the
`APT / Bash / Python / GCC` layer of the architecture.

## Size expectations

Expect roughly **250–450 MB** for the tar (the package list above is a
working system, not a minimal one) and **700 MB – 1 GB** extracted.
Sizes are recorded in `manifest.json` (`size_bytes`, `sha256`) so the
app can verify a download before extracting it, and can warn the user
about the space required.

## How the app ships and updates it

* **Bundled (offline) builds:** place `debian-arm64.tar` in
  `app/src/main/assets/` (see the note in that directory). Simple, but
  it makes the APK very large.
* **Download-on-first-run (preferred):** host the tar + `manifest.json`
  on a release page (e.g. GitHub Releases), download on first launch,
  verify the sha256 against the manifest, then extract via
  `anlr-runtime`'s `install_from_tarball`.
* **Updates:** a rootfs update is a new tar with a new manifest; the app
  installs it next to the old tree and switches over, keeping the old
  tree until the new one verifies (`anlr rootfs verify`). User data
  lives under the storage bridge (`/mnt/android`), not inside the
  rootfs, so replacing the tree does not delete user files.

See `docs/ROOTFS.md` in the repo root for the full lifecycle.
