# Rootfs lifecycle

The rootfs is a stock Debian ARM64 tree. Its lifecycle has five stages:

## 1. Build

On a Linux build host:

```bash
sudo apt-get install mmdebstrap qemu-user-static
./rootfs/build-rootfs.sh [--suite trixie] [--out debian-arm64.tar]
```

`mmdebstrap` assembles the tree (foreign-arch builds work via qemu
binfmt) and packs it as a tar. The script also writes `manifest.json`:

```json
{"name":"debian","arch":"arm64","suite":"trixie","size_bytes":0,"sha256":"…","tarball":"debian-arm64.tar"}
```

See `rootfs/README.md` for the package list and size expectations.

## 2. Ship

Two channels, same artifacts (tar + manifest):

* **Bundled:** tar in `app/src/main/assets/` — offline, huge APK.
* **Download-on-first-run (preferred):** tar + manifest hosted on a
  release page; the app downloads both on first launch.

## 3. Install

`anlr_runtime::rootfs::install_from_tarball` extracts the tar with an
explicit `tar` argv (never a shell). Before extraction, downloaded
builds verify the tar's sha256 against the manifest. The Kotlin
`RuntimeManager.installRootfsFromAssets` mirrors this on-device.

```bash
anlr rootfs install debian-arm64.tar ~/.anlr/rootfs/debian
```

## 4. Verify

```bash
anlr rootfs verify ~/.anlr/rootfs/debian
# -> /home/.../debian: Debian GNU/Linux 13 (trixie)
```

Verification checks `etc/os-release` exists and reports its
`PRETTY_NAME`. `anlr rootfs manifest <dir>` prints the recorded
name/arch/suite/path. First boot additionally writes the guest DNS
config: `anlr dns --rootfs <dir>`.

## 5. Update

An update is a new tar + manifest with a higher suite or package set:

1. Download and verify the new tar.
2. Extract it *next to* the running tree (`debian.new`).
3. `verify` the new tree; only then rename it into place.
4. Delete the old tree after the new one has booted successfully.

User files are never inside the rootfs — they live on the Android
storage bridge (`/mnt/android`) — so replacing the tree is safe.
In-guest `apt upgrade` also works day to day; a tar update is the
"factory reset / suite upgrade" path.
