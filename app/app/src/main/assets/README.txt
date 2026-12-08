ROOTFS PLACEMENT (bundled builds only)

For an offline/bundled build, place the Debian ARM64 rootfs tarball
built by rootfs/build-rootfs.sh here as:

    debian-arm64.tar

together with its manifest.json. RuntimeManager extracts it into the
app's private files directory on first run.

The preferred distribution is download-on-first-run (see
rootfs/README.md in the repo): the tarball is ~250-450 MB, which makes
bundled APKs unwieldy. When downloading, this directory stays empty.
