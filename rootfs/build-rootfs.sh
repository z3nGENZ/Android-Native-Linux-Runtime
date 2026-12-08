#!/usr/bin/env bash
# Build the Debian ARM64 root filesystem tarball for
# Android-Native-Linux-Runtime.
#
# Uses mmdebstrap (a modern, unprivileged debootstrap replacement) to
# assemble a Debian tree for arm64 and pack it as a tar. The tar is what
# the Android app ships / downloads and what `anlr rootfs install`
# extracts on the device.
#
# Usage:
#   ./build-rootfs.sh [--suite trixie] [--out debian-arm64.tar]
#
# Environment:
#   SUITE   Debian suite (default: trixie)
#   OUT     Output tar path (default: <this dir>/debian-arm64.tar)

set -euo pipefail

SUITE="${SUITE:-trixie}"
SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
OUT="${OUT:-${SCRIPT_DIR}/debian-arm64.tar}"
ARCH="arm64"

# Packages the guest needs out of the box: a shell, apt, and the
# toolchain the project promises (Python, GCC), plus basic networking
# and process tools.
INCLUDE="bash,apt,python3,python3-minimal,gcc,libc6-dev,iproute2,iputils-ping,curl,ca-certificates,coreutils,procps"

while [[ $# -gt 0 ]]; do
    case "$1" in
        --suite)
            SUITE="$2"; shift 2 ;;
        --out)
            OUT="$2"; shift 2 ;;
        -h|--help)
            grep '^#' "$0" | head -n 20; exit 0 ;;
        *)
            echo "build-rootfs: unknown argument '$1'" >&2; exit 2 ;;
    esac
done

if ! command -v mmdebstrap >/dev/null 2>&1; then
    echo "build-rootfs: mmdebstrap is not installed." >&2
    echo "Install it first, e.g.:  sudo apt-get install mmdebstrap" >&2
    exit 1
fi

echo "==> Building Debian ${SUITE} (${ARCH}) rootfs -> ${OUT}"
echo "==> Packages: ${INCLUDE}"

# --format=tar writes the rootfs as a tar archive directly.
# Foreign (arm64 on an x86_64 host) builds work because mmdebstrap uses
# qemu binfmt for the few maintainer scripts that must run.
mmdebstrap \
    --architectures="${ARCH}" \
    --include="${INCLUDE}" \
    --format=tar \
    "${SUITE}" \
    "${OUT}"

echo "==> Generating manifest.json"
SIZE_BYTES="$(stat -c %s "${OUT}")"
SHA256="$(sha256sum "${OUT}" | awk '{print $1}')"
MANIFEST="$(dirname "${OUT}")/manifest.json"
cat > "${MANIFEST}" <<EOF
{"name":"debian","arch":"${ARCH}","suite":"${SUITE}","size_bytes":${SIZE_BYTES},"sha256":"${SHA256}","tarball":"$(basename "${OUT}")"}
EOF

echo "==> Done"
echo "    tarball : ${OUT} (${SIZE_BYTES} bytes)"
echo "    sha256  : ${SHA256}"
echo "    manifest: ${MANIFEST}"
