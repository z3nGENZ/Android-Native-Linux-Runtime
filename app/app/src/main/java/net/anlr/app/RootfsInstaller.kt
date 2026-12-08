package net.anlr.app

import android.system.Os
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.file.Files
import java.security.MessageDigest

/**
 * Downloads and installs Debian rootfs tarballs.
 *
 * Android apps cannot rely on a system `tar`, and the tarballs contain
 * symlinks/hardlinks an ordinary extractor would mangle, so extraction
 * uses a small hand-written USTAR reader (see [installTar]).
 *
 * All functions block — call them from a background thread.
 */
object RootfsInstaller {

    private const val BLOCK = 512

    /** Directory the (single) installed rootfs lives in. */
    fun rootfsDir(filesDir: File): File = File(filesDir, "rootfs/debian")

    /** Installed = the extraction completed (os-release is present). */
    fun isInstalled(filesDir: File): Boolean =
        File(rootfsDir(filesDir), "etc/os-release").isFile

    data class InstalledInfo(val prettyName: String, val sizeBytes: Long)

    /** PRETTY_NAME + on-disk size of the installed rootfs, or null. */
    fun installedInfo(filesDir: File): InstalledInfo? {
        val dir = rootfsDir(filesDir)
        val osRelease = File(dir, "etc/os-release")
        if (!osRelease.isFile) return null
        val pretty = try {
            osRelease.readLines()
                .firstOrNull { it.startsWith("PRETTY_NAME=") }
                ?.removePrefix("PRETTY_NAME=")
                ?.trim()
                ?.trim('"')
                ?: "Debian"
        } catch (e: IOException) {
            "Debian"
        }
        return InstalledInfo(pretty, dirSize(dir))
    }

    private fun dirSize(root: File): Long {
        var total = 0L
        root.walkTopDown()
            .onEnter { !Files.isSymbolicLink(it.toPath()) }
            .forEach { f ->
                if (f.isFile && !Files.isSymbolicLink(f.toPath())) total += f.length()
            }
        return total
    }

    /**
     * Stream-download [release] to [destFile], reporting integer
     * percent progress whenever the total size is known (server
     * Content-Length, else the catalog size); 100 is always reported
     * at the end. When the release
     * carries a SHA-256, the digest is computed while streaming and
     * verified at the end; a mismatch deletes the file and throws.
     */
    fun download(release: RootfsRelease, destFile: File, onProgress: (Int) -> Unit) {
        // Up to 3 attempts for transient network failures. HTTP errors
        // are surfaced with a human-readable hint.
        var lastError: Exception? = null
        repeat(3) { attempt ->
            try {
                downloadOnce(release, destFile, onProgress)
                return
            } catch (e: Exception) {
                lastError = e
                destFile.delete()
                if (attempt < 2) Thread.sleep(2_000)
            }
        }
        throw lastError ?: IOException("Download failed")
    }

    private fun downloadOnce(release: RootfsRelease, destFile: File, onProgress: (Int) -> Unit) {
        destFile.parentFile?.mkdirs()
        val conn = URL(release.url).openConnection() as HttpURLConnection
        conn.connectTimeout = 30_000
        conn.readTimeout = 60_000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "ANLR/0.2")
        try {
            conn.connect()
            if (conn.responseCode !in 200..299) {
                throw IOException(
                    when (conn.responseCode) {
                        404 -> "Download failed: HTTP 404 — this image is not available yet. Please try again in a few minutes."
                        403 -> "Download failed: HTTP 403 — rate limited by the server. Please try again later."
                        else -> "Download failed: HTTP ${conn.responseCode}"
                    }
                )
            }
            val total = when {
                conn.contentLengthLong > 0 -> conn.contentLengthLong
                release.sizeBytes > 0 -> release.sizeBytes
                else -> -1L
            }
            val digest =
                if (release.sha256.isNotEmpty()) MessageDigest.getInstance("SHA-256") else null
            var downloaded = 0L
            var lastPct = -1
            try {
                conn.inputStream.use { input ->
                    BufferedOutputStream(FileOutputStream(destFile)).use { output ->
                        val buf = ByteArray(128 * 1024)
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            output.write(buf, 0, n)
                            digest?.update(buf, 0, n)
                            downloaded += n
                            if (total > 0) {
                                val pct = (downloaded * 100 / total).toInt().coerceIn(0, 100)
                                if (pct != lastPct) {
                                    lastPct = pct
                                    onProgress(pct)
                                }
                            }
                        }
                        output.flush()
                    }
                }
            } catch (e: Exception) {
                destFile.delete()
                throw e
            }
            if (digest != null) {
                val actual = digest.digest().joinToString("") { "%02x".format(it) }
                if (!actual.equals(release.sha256, ignoreCase = true)) {
                    destFile.delete()
                    throw IOException("Checksum mismatch — the download was corrupted and has been deleted.")
                }
            }
            onProgress(100)
        } finally {
            conn.disconnect()
        }
    }

    /**
     * Extract [tarFile] into [destDir] with a hand-written USTAR reader.
     *
     * Supported: regular files ('0', '\0', '7'), directories ('5'),
     * symlinks ('2', via Os.symlink), hardlinks ('1', via Os.link with
     * a copy fallback), the USTAR prefix field, and GNU longname /
     * longlink records ('L' / 'K'). Skipped: device nodes and FIFOs
     * ('3', '4', '6' — an app cannot create them, and PRoot binds the
     * host /dev anyway) and PAX headers ('x', 'g' — their data blocks
     * are consumed but not interpreted).
     *
     * File modes from the tar headers are applied with Os.chmod so
     * executables inside the rootfs (apt, dpkg, shells) stay runnable.
     * Entries whose canonical path would escape [destDir] are dropped.
     * [onProgress] receives the running entry count.
     */
    fun installTar(tarFile: File, destDir: File, onProgress: (entries: Int) -> Unit = {}) {
        destDir.mkdirs()
        val destCanonical = destDir.canonicalFile
        BufferedInputStream(FileInputStream(tarFile), 256 * 1024).use { input ->
            val header = ByteArray(BLOCK)
            var pendingName: String? = null // GNU 'L' longname for the next entry
            var pendingLink: String? = null // GNU 'K' longlink for the next entry
            var entries = 0
            while (true) {
                if (!readFully(input, header)) break
                if (header.all { it == 0.toByte() }) break // end-of-archive blocks

                val name = pendingName ?: run {
                    val base = parseField(header, 0, 100)
                    val prefix = parseField(header, 345, 155)
                    if (prefix.isNotEmpty()) "$prefix/$base" else base
                }
                pendingName = null
                val linkName = pendingLink ?: parseField(header, 157, 100)
                pendingLink = null
                val size = parseNumeric(header, 124, 12)
                val mode = parseNumeric(header, 100, 8).toInt()
                val type = header[156].toInt().toChar()
                val dataBytes = ((size + BLOCK - 1) / BLOCK) * BLOCK

                when (type) {
                    'L' -> {
                        pendingName = readDataAsString(input, size)
                        skipFully(input, dataBytes - size)
                    }
                    'K' -> {
                        pendingLink = readDataAsString(input, size)
                        skipFully(input, dataBytes - size)
                    }
                    'x', 'g', '3', '4', '6' -> skipFully(input, dataBytes)
                    '5' -> {
                        resolveInside(destCanonical, name)?.let { dir ->
                            dir.mkdirs()
                            applyMode(dir, mode)
                        }
                        skipFully(input, dataBytes)
                    }
                    '2' -> {
                        resolveInside(destCanonical, name)?.let { link ->
                            link.parentFile?.mkdirs()
                            if (link.exists() || Files.isSymbolicLink(link.toPath())) link.delete()
                            try {
                                Os.symlink(linkName, link.absolutePath)
                            } catch (e: Exception) {
                                // Symlink unsupported here — leave absent
                                // rather than aborting the whole install.
                            }
                        }
                        skipFully(input, dataBytes)
                    }
                    '1' -> {
                        val link = resolveInside(destCanonical, name)
                        val target = resolveInside(destCanonical, linkName)
                        if (link != null) {
                            link.parentFile?.mkdirs()
                            if (link.exists() || Files.isSymbolicLink(link.toPath())) link.delete()
                            var linked = false
                            if (target != null && target.isFile) {
                                try {
                                    Os.link(target.absolutePath, link.absolutePath)
                                    linked = true
                                } catch (e: Exception) {
                                    // fall through to copy
                                }
                                if (!linked) {
                                    try {
                                        target.copyTo(link, overwrite = true)
                                    } catch (e: Exception) {
                                        // leave absent; not fatal
                                    }
                                }
                            }
                        }
                        skipFully(input, dataBytes)
                    }
                    else -> {
                        // '0', '\0', '7' and anything unknown: regular file.
                        val file = resolveInside(destCanonical, name)
                        if (file == null) {
                            skipFully(input, dataBytes)
                        } else {
                            file.parentFile?.mkdirs()
                            when {
                                Files.isSymbolicLink(file.toPath()) -> file.delete()
                                file.isDirectory -> file.deleteRecursively()
                            }
                            writeFileData(input, file, size)
                            skipFully(input, dataBytes - size)
                            applyMode(file, mode)
                        }
                    }
                }
                entries++
                if (entries % 100 == 0) onProgress(entries)
            }
            onProgress(entries)
        }
    }

    /** Delete the installed rootfs (does not follow symlinks). */
    fun delete(filesDir: File): Boolean {
        val dir = rootfsDir(filesDir)
        if (!dir.exists() && !Files.isSymbolicLink(dir.toPath())) return true
        return deleteNoFollow(dir)
    }

    private fun deleteNoFollow(file: File): Boolean {
        val isLink = try {
            Files.isSymbolicLink(file.toPath())
        } catch (e: Exception) {
            false
        }
        if (!isLink && file.isDirectory) {
            file.listFiles()?.forEach { deleteNoFollow(it) }
        }
        return file.delete()
    }

    // ---- USTAR helpers -------------------------------------------------

    /** Resolve [rawName] inside [destCanonical]; null when it escapes. */
    private fun resolveInside(destCanonical: File, rawName: String): File? {
        val clean = rawName.trim().removePrefix("./").removePrefix("/")
        if (clean.isEmpty() || clean == ".") return null
        val target = File(destCanonical, clean).canonicalFile
        val destPath = destCanonical.path
        return if (target.path == destPath ||
            target.path.startsWith(destPath + File.separator)
        ) {
            target
        } else {
            null
        }
    }

    private fun parseField(header: ByteArray, offset: Int, length: Int): String {
        var end = offset
        val limit = offset + length
        while (end < limit && header[end] != 0.toByte()) end++
        return String(header, offset, end - offset, Charsets.UTF_8)
    }

    /** Octal numeric field; also handles the base-256 binary variant. */
    private fun parseNumeric(header: ByteArray, offset: Int, length: Int): Long {
        if (header[offset].toInt() and 0x80 != 0) {
            var value = (header[offset].toInt() and 0x7F).toLong()
            for (i in offset + 1 until offset + length) {
                value = (value shl 8) or (header[i].toInt() and 0xFF).toLong()
            }
            return value
        }
        val s = String(header, offset, length, Charsets.US_ASCII)
        val digits = s.trim(' ', '\u0000').takeWhile { it in '0'..'7' }
        return if (digits.isEmpty()) 0L else digits.toLong(8)
    }

    private fun applyMode(file: File, mode: Int) {
        if (mode == 0) return
        try {
            Os.chmod(file.absolutePath, mode and 0xFFF)
        } catch (e: Exception) {
            if (mode and 0x49 != 0) file.setExecutable(true, false) // any x bit (0o111)
        }
    }

    /** Read exactly [buf].size bytes; false on EOF (clean or partial). */
    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    private fun readDataAsString(input: InputStream, size: Long): String {
        val bytes = ByteArray(size.toInt())
        var off = 0
        while (off < bytes.size) {
            val n = input.read(bytes, off, bytes.size - off)
            if (n < 0) break
            off += n
        }
        return String(bytes, 0, off, Charsets.UTF_8)
    }

    private fun writeFileData(input: InputStream, file: File, size: Long) {
        BufferedOutputStream(FileOutputStream(file)).use { out ->
            var remaining = size
            val buf = ByteArray(128 * 1024)
            while (remaining > 0) {
                val toRead = minOf(buf.size.toLong(), remaining).toInt()
                val n = input.read(buf, 0, toRead)
                if (n < 0) throw IOException("Unexpected end of tar archive")
                out.write(buf, 0, n)
                remaining -= n
            }
        }
    }

    private fun skipFully(input: InputStream, bytes: Long) {
        var remaining = bytes
        while (remaining > 0) {
            val skipped = input.skip(remaining)
            if (skipped <= 0) {
                if (input.read() < 0) return
                remaining--
            } else {
                remaining -= skipped
            }
        }
    }
}
