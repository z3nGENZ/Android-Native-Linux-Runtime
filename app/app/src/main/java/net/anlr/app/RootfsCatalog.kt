package net.anlr.app

/**
 * One downloadable Debian rootfs image in the catalog.
 *
 * [sizeBytes] is the exact tarball size when known (used as the
 * progress denominator when the server sends no Content-Length);
 * 0 means "unknown — show [sizeLabel] only". [sha256] is the expected
 * hex digest of the tarball; empty means verification is skipped
 * (used for the minimal images until their digests are published).
 */
data class RootfsRelease(
    val id: String,
    val name: String,
    val desc: String,
    val sizeBytes: Long,
    val sizeLabel: String,
    val sha256: String,
    val url: String
)

/** The built-in rootfs download catalog (ANLR GitHub releases). */
object RootfsCatalog {

    private const val BASE =
        "https://github.com/z3nGENZ/Android-Native-Linux-Runtime/releases/download/v0.2.0"

    val RELEASES: List<RootfsRelease> = listOf(
        RootfsRelease(
            id = "debian-13-standard",
            name = "Debian 13 (Trixie) — Standard",
            desc = "Full base + Python 3 + GCC. Best for development.",
            sizeBytes = 487411200L,
            sizeLabel = "487 MB",
            sha256 = "8935478796c6ac012a4af4c87b9bf2a84232f72e45a08424e9b1425f8aea1c07",
            url = "$BASE/debian-arm64.tar"
        ),
        RootfsRelease(
            id = "debian-13-minimal",
            name = "Debian 13 (Trixie) — Minimal",
            desc = "Bash + apt only. Small and fast to download.",
            sizeBytes = 234667520L,
            sizeLabel = "224 MB",
            sha256 = "d26197a1a589450aac7b52af6a99349941f4b806e09c4c9ac23880d7ed6695f6",
            url = "$BASE/debian-trixie-minimal-arm64.tar"
        ),
        RootfsRelease(
            id = "debian-12-minimal",
            name = "Debian 12 (Bookworm) — Minimal",
            desc = "Previous stable, bash + apt.",
            sizeBytes = 283348480L,
            sizeLabel = "271 MB",
            sha256 = "b851c5fa682f56d23ff43ff3084d0fae328a643bbbf1042e3a01f20a88b896d8",
            url = "$BASE/debian-bookworm-minimal-arm64.tar"
        )
    )
}

/** Compact human-readable byte size, e.g. "487 MB", "1.2 GB". */
internal fun formatBytes(bytes: Long): String = when {
    bytes >= 1_000_000_000L -> String.format("%.1f GB", bytes / 1e9)
    bytes >= 1_000_000L -> String.format("%.0f MB", bytes / 1e6)
    bytes >= 1_000L -> String.format("%.0f KB", bytes / 1e3)
    else -> "$bytes B"
}
