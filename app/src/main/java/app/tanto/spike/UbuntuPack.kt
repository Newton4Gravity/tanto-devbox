package app.tanto.spike

import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.channels.Channels
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.zip.GZIPInputStream

// Slice 3 — pinned slim Ubuntu 24.04 rootfs pack.
//
// Contract (docs/SLICE3_UBUNTU_PACK.md):
//  - The pack is pinned in-repo by URL + exact byte size + SHA-256.
//    The hash is the trust anchor: a download that does not end at
//    the pinned hash is deleted and never extracted, and the prior
//    rootfs is left untouched (corrupt-pack rollback by construction).
//  - Download is resumable (HTTP Range against the .part file). A
//    server that ignores Range (200) restarts the part file instead
//    of appending a second copy. An interrupted download keeps its
//    .part for the next attempt; only a full-size hash mismatch or
//    an oversize stream deletes it.
//  - Install extracts to a staging directory, validates it, then
//    swaps directories with renames on the same filesystem:
//    rootfs -> rootfs.prev, staging -> rootfs. Any failure before
//    the swap leaves the running rootfs alone; a failed second
//    rename renames rootfs.prev back. Rollback swaps rootfs and
//    rootfs.prev, so it is itself reversible.
//  - State, home and workspaces live OUTSIDE the rootfs and are
//    bind-mounted in (ProotArgv), so a rootfs wipe/swap/rollback
//    cannot take user state with it.

data class PackManifest(
    val id: String,
    val fileName: String,
    val url: String,
    val sha256: String,
    val sizeBytes: Long,
    val sha256SumsUrl: String,
) {
    init {
        require(sha256.matches(Regex("[0-9a-f]{64}"))) { "sha256 must be 64 lowercase hex" }
        require(sizeBytes > 0) { "sizeBytes must be positive" }
        require(url.startsWith("https://")) { "pack url must be https" }
    }

    /** Human size shown before any fetch, e.g. "28.5 MiB (29,936,675 bytes)". */
    fun sizeLabel(): String {
        val mib = sizeBytes / (1024.0 * 1024.0)
        val grouped = "%,d".format(sizeBytes)
        return "%.1f MiB (%s bytes)".format(mib, grouped)
    }
}

object UbuntuPackPin {
    // Ubuntu Base 24.04.5 arm64, the current 24.04 point release at
    // pin time (2026-12-29). SHA-256 read live from Canonical's
    // SHA256SUMS in the same release directory; exact byte size
    // cross-checked against mirror listings (28.5 MiB). Re-pin by
    // changing this one manifest and docs/SLICE3_UBUNTU_PACK.md.
    val MANIFEST = PackManifest(
        id = "ubuntu-base-24.04.5-arm64",
        fileName = "ubuntu-base-24.04.5-base-arm64.tar.gz",
        url = "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/" +
            "ubuntu-base-24.04.5-base-arm64.tar.gz",
        sha256 = "a91d5a93010193712d346d761372b7c9db6dfcf093893161c64ca107f05914f2",
        sizeBytes = 29_936_675L,
        sha256SumsUrl =
            "https://cdimage.ubuntu.com/ubuntu-base/releases/24.04.5/release/SHA256SUMS",
    )
}

/** On-disk layout. Everything under filesDir; rootfs is swappable. */
class PackLayout(
    val filesDir: File,
    val manifest: PackManifest = UbuntuPackPin.MANIFEST,
) {
    val packDir = File(filesDir, "pack")
    val partFile = File(packDir, manifest.fileName + ".part")
    val archiveFile = File(packDir, manifest.fileName)
    val rootfs = File(filesDir, "rootfs")
    val previousRootfs = File(filesDir, "rootfs.prev")
    val stagingRootfs = File(filesDir, "rootfs.staging")
    // Outside the rootfs, bind-mounted in: survive swap/rollback/wipe.
    val home = File(filesDir, "home")
    val workspaces = File(filesDir, "workspaces")
    // Host-only supervisor state (SupervisorStore): NEVER bind-mounted
    // into the guest, so guest code cannot read or tamper with the
    // supervisor snapshot/log. Guest-visible state gets its own dir.
    val state = File(filesDir, "state")
    val guestState = File(filesDir, "guest-state")
    val tmp = File(filesDir, "guest-state/tmp")
    val cache = File(filesDir, "guest-state/cache")

    /** Every host dir the guest/daemon assumes, created before launch. */
    fun ensureHostDirs() {
        for (dir in listOf(packDir, home, workspaces, guestState, tmp, cache)) {
            if (!dir.isDirectory && !dir.mkdirs() && !dir.isDirectory) {
                throw IOException("cannot create ${dir.absolutePath}")
            }
        }
    }
}

enum class PackPhase { NOT_DOWNLOADED, PARTIAL, DOWNLOADED, INSTALLED }

data class PackStatus(
    val phase: PackPhase,
    val downloadedBytes: Long,
    val totalBytes: Long,
    val installedId: String?,
    val hasPrevious: Boolean,
) {
    fun statusLine(): String =
        "pack=$phase downloaded=$downloadedBytes/$totalBytes " +
            "installed=${installedId ?: "none"} previous=$hasPrevious"
}

class PackException(message: String) : IOException(message)

/** One HTTP response, abstracted so resume logic is JVM-testable. */
class DownloadResponse(
    val statusCode: Int,
    /** Raw Content-Range header, e.g. "bytes 100-199/200", or null. */
    val contentRange: String?,
    val body: InputStream?,
)

object PackPolicy {
    // Headroom demanded on top of the remaining download before a
    // fetch starts: extraction of a ~30 MiB base tarball plus the
    // kept previous rootfs. A preflight estimate, not a measurement.
    const val EXTRACT_HEADROOM_BYTES = 256L * 1024 * 1024

    /** Range header for resuming at [offset], or null for a fresh GET. */
    fun rangeHeader(offset: Long): String? =
        if (offset > 0) "bytes=$offset-" else null

    /** Start offset from a Content-Range header, or null if unparsable. */
    fun contentRangeStart(header: String?): Long? {
        if (header == null) return null
        val match = Regex("""bytes (\d+)-\d+/(\d+|\*)""").matchEntire(header.trim())
            ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    /** Total size from a Content-Range header, or null if "*" / absent. */
    fun contentRangeTotal(header: String?): Long? {
        if (header == null) return null
        val match = Regex("""bytes \d+-\d+/(\d+)""").matchEntire(header.trim())
            ?: return null
        return match.groupValues[1].toLongOrNull()
    }

    fun diskPreflightOk(usableBytes: Long, alreadyDownloaded: Long, totalBytes: Long): Boolean {
        val remaining = (totalBytes - alreadyDownloaded).coerceAtLeast(0)
        return usableBytes >= remaining + EXTRACT_HEADROOM_BYTES
    }
}

class UbuntuPackInstaller(
    val layout: PackLayout,
    val manifest: PackManifest = layout.manifest,
    private val openDownload: (url: String, rangeHeader: String?) -> DownloadResponse =
        ::httpDownload,
    private val usableSpace: () -> Long = { layout.filesDir.usableSpace },
) {
    companion object {
        const val MARKER_NAME = ".tanto-pack"
        private const val BUFFER = 64 * 1024
    }

    fun status(): PackStatus {
        val installedId = readMarker(layout.rootfs)
        val phase = when {
            installedId != null -> PackPhase.INSTALLED
            layout.archiveFile.isFile &&
                layout.archiveFile.length() == manifest.sizeBytes ->
                PackPhase.DOWNLOADED
            layout.partFile.isFile && layout.partFile.length() > 0 ->
                PackPhase.PARTIAL
            else -> PackPhase.NOT_DOWNLOADED
        }
        val downloaded = when {
            layout.archiveFile.isFile -> layout.archiveFile.length()
            layout.partFile.isFile -> layout.partFile.length()
            else -> 0L
        }
        return PackStatus(
            phase = phase,
            downloadedBytes = downloaded,
            totalBytes = manifest.sizeBytes,
            installedId = installedId,
            hasPrevious = readMarker(layout.previousRootfs) != null,
        )
    }

    private fun readMarker(rootfs: File): String? {
        val marker = File(rootfs, MARKER_NAME)
        if (!marker.isFile) return null
        return marker.readLines().firstOrNull { it.startsWith("id=") }
            ?.removePrefix("id=")?.trim()?.ifEmpty { null }
    }

    /**
     * Download (resuming any .part) and verify the pinned hash.
     * Returns the verified archive file. On failure the prior
     * rootfs and any verified archive are untouched; a partial
     * .part is kept for resume unless it is provably corrupt.
     */
    fun download(onProgress: (downloaded: Long, total: Long) -> Unit = { _, _ -> }): File {
        layout.ensureHostDirs()
        if (layout.archiveFile.isFile &&
            layout.archiveFile.length() == manifest.sizeBytes &&
            sha256(layout.archiveFile) == manifest.sha256
        ) {
            onProgress(manifest.sizeBytes, manifest.sizeBytes)
            return layout.archiveFile
        }

        var partLen = if (layout.partFile.isFile) layout.partFile.length() else 0L
        if (partLen > manifest.sizeBytes) {
            // Cannot be a prefix of the pinned file; start over.
            layout.partFile.delete()
            partLen = 0
        }
        if (!PackPolicy.diskPreflightOk(usableSpace(), partLen, manifest.sizeBytes)) {
            throw PackException(
                "disk preflight: need ${manifest.sizeBytes - partLen} download bytes " +
                    "+ ${PackPolicy.EXTRACT_HEADROOM_BYTES} headroom, " +
                    "usable=${usableSpace()}"
            )
        }

        // At most two passes: a full-size corrupt .part is deleted and
        // fetched fresh once; a second hash mismatch is terminal.
        repeat(2) { attempt ->
            partLen = if (layout.partFile.isFile) layout.partFile.length() else 0L
            if (partLen < manifest.sizeBytes) {
                fetchIntoPart(partLen, onProgress)
            }
            val len = if (layout.partFile.isFile) layout.partFile.length() else 0L
            if (len != manifest.sizeBytes) {
                throw PackException(
                    "incomplete download: $len/${manifest.sizeBytes} bytes " +
                        "(kept .part for resume)"
                )
            }
            val digest = sha256(layout.partFile)
            if (digest == manifest.sha256) {
                promotePartToArchive()
                onProgress(manifest.sizeBytes, manifest.sizeBytes)
                return layout.archiveFile
            }
            // Full size but wrong hash: resuming can never heal this.
            layout.partFile.delete()
            if (attempt == 1) {
                throw PackException(
                    "sha256 mismatch: got $digest, pinned ${manifest.sha256} " +
                        "(.part deleted, prior rootfs untouched)"
                )
            }
        }
        throw PackException("download failed") // unreachable
    }

    private fun fetchIntoPart(
        offset: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        val response = openDownload(manifest.url, PackPolicy.rangeHeader(offset))
        val body = response.body
        when (response.statusCode) {
            206 -> {
                val start = PackPolicy.contentRangeStart(response.contentRange)
                val total = PackPolicy.contentRangeTotal(response.contentRange)
                if (start != offset) {
                    body?.close()
                    throw PackException(
                        "resume rejected: Content-Range start=$start, wanted $offset " +
                            "(kept .part)"
                    )
                }
                if (total != null && total != manifest.sizeBytes) {
                    body?.close()
                    throw PackException(
                        "server total $total != pinned ${manifest.sizeBytes} (kept .part)"
                    )
                }
                streamToPart(body, append = true, startAt = offset, onProgress)
            }
            200 -> {
                // Server ignored Range: restart from zero rather than
                // appending a second copy onto the partial prefix.
                streamToPart(body, append = false, startAt = 0, onProgress)
            }
            416 -> {
                body?.close()
                if (offset == manifest.sizeBytes) return // verify step decides
                layout.partFile.delete()
                throw PackException(
                    "range not satisfiable at $offset/${manifest.sizeBytes}; " +
                        ".part deleted, retry to fetch fresh"
                )
            }
            else -> {
                body?.close()
                throw PackException(
                    "download HTTP ${response.statusCode} at offset $offset (kept .part)"
                )
            }
        }
    }

    private fun streamToPart(
        body: InputStream?,
        append: Boolean,
        startAt: Long,
        onProgress: (Long, Long) -> Unit,
    ) {
        if (body == null) throw PackException("download: empty response body")
        var written = startAt
        body.use { input ->
            FileOutputStream(layout.partFile, append).use { out ->
                val buf = ByteArray(BUFFER)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    written += n
                    if (written > manifest.sizeBytes) {
                        out.close()
                        layout.partFile.delete()
                        throw PackException(
                            "server sent more than pinned ${manifest.sizeBytes} " +
                                "bytes; .part deleted"
                        )
                    }
                    out.write(buf, 0, n)
                    onProgress(written, manifest.sizeBytes)
                }
                out.flush()
                out.fd.sync()
            }
        }
    }

    private fun promotePartToArchive() {
        // Replace any stale/corrupt archive only now that the new
        // bytes are hash-verified. Rename within one directory.
        val stale = File(layout.packDir, manifest.fileName + ".stale")
        stale.delete()
        val hadArchive = layout.archiveFile.exists()
        if (hadArchive && !layout.archiveFile.renameTo(stale)) {
            throw PackException("cannot move stale archive aside")
        }
        if (!layout.partFile.renameTo(layout.archiveFile)) {
            if (hadArchive) stale.renameTo(layout.archiveFile) // rollback
            throw PackException("cannot promote .part to archive (kept .part)")
        }
        stale.delete()
    }

    /**
     * Extract the verified archive to staging, validate, atomic-swap
     * into place, keeping the old rootfs as rootfs.prev for rollback.
     */
    fun install(): PackStatus {
        layout.ensureHostDirs()
        if (!layout.archiveFile.isFile ||
            layout.archiveFile.length() != manifest.sizeBytes ||
            sha256(layout.archiveFile) != manifest.sha256
        ) {
            throw PackException("install refused: archive missing or hash mismatch")
        }
        layout.stagingRootfs.deleteRecursively()
        if (!layout.stagingRootfs.mkdirs()) {
            throw PackException("cannot create staging rootfs")
        }
        try {
            val stats = TarGzExtractor.extract(layout.archiveFile, layout.stagingRootfs)
            validateRootfs(layout.stagingRootfs)
            File(layout.stagingRootfs, MARKER_NAME).writeText(
                "id=${manifest.id}\nsha256=${manifest.sha256}\n" +
                    "entries=${stats.entries}\nfiles=${stats.files}\n" +
                    "extractedBytes=${stats.bytes}\nskipped=${stats.skipped}\n"
            )
        } catch (e: Exception) {
            layout.stagingRootfs.deleteRecursively()
            throw PackException("extract failed, prior rootfs untouched: ${e.message}")
        }
        swapInStaging()
        return status()
    }

    private fun validateRootfs(dir: File) {
        val osRelease = File(dir, "etc/os-release")
        if (!osRelease.isFile) throw PackException("staging rootfs lacks etc/os-release")
        val shell = File(dir, "bin/sh")
        val usrShell = File(dir, "usr/bin/sh")
        if (!Files.exists(shell.toPath()) && !Files.exists(usrShell.toPath())) {
            throw PackException("staging rootfs lacks bin/sh")
        }
    }

    private fun swapInStaging() {
        var movedCurrent = false
        if (layout.rootfs.exists()) {
            // One level of rollback: the older previous makes room
            // only after the new staging rootfs is fully validated.
            layout.previousRootfs.deleteRecursively()
            if (!layout.rootfs.renameTo(layout.previousRootfs)) {
                layout.stagingRootfs.deleteRecursively()
                throw PackException("swap failed moving current rootfs aside; unchanged")
            }
            movedCurrent = true
        }
        if (!layout.stagingRootfs.renameTo(layout.rootfs)) {
            if (movedCurrent) {
                // Rollback: put the prior rootfs back where it was.
                layout.previousRootfs.renameTo(layout.rootfs)
            }
            layout.stagingRootfs.deleteRecursively()
            throw PackException("swap failed installing staging rootfs; rolled back")
        }
    }

    /** Swap rootfs <-> rootfs.prev. Reversible: rollback again undoes it. */
    fun rollback(): PackStatus {
        if (readMarker(layout.previousRootfs) == null) {
            throw PackException("rollback refused: no previous rootfs")
        }
        val tmp = File(layout.filesDir, "rootfs.rollback-tmp")
        tmp.deleteRecursively()
        val hadCurrent = layout.rootfs.exists()
        if (hadCurrent && !layout.rootfs.renameTo(tmp)) {
            throw PackException("rollback failed moving current rootfs aside; unchanged")
        }
        if (!layout.previousRootfs.renameTo(layout.rootfs)) {
            if (hadCurrent) tmp.renameTo(layout.rootfs)
            throw PackException("rollback failed; current rootfs restored")
        }
        if (hadCurrent && !tmp.renameTo(layout.previousRootfs)) {
            throw PackException(
                "rollback installed previous rootfs but could not park the " +
                    "replaced one as rootfs.prev"
            )
        }
        return status()
    }

    fun sha256(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buf = ByteArray(BUFFER)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                digest.update(buf, 0, n)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

private fun httpDownload(url: String, rangeHeader: String?): DownloadResponse {
    val conn = URL(url).openConnection() as HttpURLConnection
    conn.connectTimeout = 30_000
    conn.readTimeout = 120_000
    conn.instanceFollowRedirects = true
    conn.setRequestProperty("User-Agent", "TantoDevBox-spike")
    if (rangeHeader != null) conn.setRequestProperty("Range", rangeHeader)
    val code = conn.responseCode
    val body = if (code in 200..299) conn.inputStream else null
    return DownloadResponse(code, conn.getHeaderField("Content-Range"), body)
}

/**
 * Minimal tar.gz extractor (ustar + pax path/linkpath + GNU long
 * name/link). Zero-dependency by design: no new library enters the
 * APK for one archive format. Safety rules:
 *  - entry paths must normalize inside the destination (no absolute
 *    paths, no ".." escapes) or the whole extraction aborts;
 *  - a symlinked parent can never redirect a write outside:
 *    parent components are resolved one by one without following
 *    symlinks (never recursive mkdirs() on an archive path), a
 *    symlinked component is only traversed when its canonical
 *    target stays inside the destination, and containment is
 *    re-checked immediately before each creation. Symlink leaves
 *    themselves may still point anywhere (guest-absolute links
 *    such as bin/sh -> /usr/bin/sh are legitimate rootfs content;
 *    they are created, never traversed, by the extractor);
 *  - device/fifo entries are skipped (PRoot binds host /dev);
 *  - entry-count and extracted-byte caps abort a hostile archive.
 * Ownership is not applied (single-uid app storage; PRoot fake-root
 * presents uid 0). Modes are applied best-effort, dirs last.
 */
object TarGzExtractor {
    const val MAX_ENTRIES = 100_000
    const val MAX_EXTRACTED_BYTES = 512L * 1024 * 1024
    const val MAX_FILE_BYTES = 256L * 1024 * 1024

    data class Stats(val entries: Int, val files: Int, val bytes: Long, val skipped: Int)

    fun extract(archive: File, destDir: File): Stats {
        val destCanon = destDir.canonicalFile
        var entries = 0
        var files = 0
        var bytes = 0L
        var skipped = 0
        var paxPath: String? = null
        var paxLink: String? = null
        var gnuLongName: String? = null
        var gnuLongLink: String? = null
        val dirModes = mutableListOf<Pair<File, Int>>()

        GZIPInputStream(FileInputStream(archive)).use { input ->
            val header = ByteArray(512)
            while (true) {
                if (!readFully(input, header)) break
                if (header.all { it == 0.toByte() }) break // end blocks
                entries++
                if (entries > MAX_ENTRIES) {
                    throw PackException("tar entry cap $MAX_ENTRIES exceeded")
                }
                val name = field(header, 0, 100)
                val prefix = field(header, 345, 155)
                val mode = octal(header, 100, 8).toInt()
                val size = octal(header, 124, 12)
                val type = header[156].toInt().toChar()
                val linkName = field(header, 157, 100)
                if (size < 0) throw PackException("tar entry with negative size: $name")

                when (type) {
                    'x', 'g' -> { // pax extended / global header
                        val data = readEntryBytes(input, size)
                        if (type == 'x') {
                            val parsed = parsePax(data)
                            paxPath = parsed["path"] ?: paxPath
                            paxLink = parsed["linkpath"] ?: paxLink
                        }
                        continue
                    }
                    'L' -> {
                        gnuLongName = readEntryBytes(input, size)
                            .toString(Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                    'K' -> {
                        gnuLongLink = readEntryBytes(input, size)
                            .toString(Charsets.UTF_8).trimEnd('\u0000')
                        continue
                    }
                }

                val rawPath = paxPath ?: gnuLongName
                    ?: if (prefix.isNotEmpty()) "$prefix/$name" else name
                val rawLink = paxLink ?: gnuLongLink ?: linkName
                paxPath = null; paxLink = null
                gnuLongName = null; gnuLongLink = null

                val rel = normalizeEntryPath(rawPath)
                if (rel == null) {
                    if (rawPath.trim('/').isEmpty() || rawPath == "./") {
                        skipEntry(input, size); skipped++; continue
                    }
                    throw PackException("tar entry escapes destination: $rawPath")
                }
                val parts = rel.split('/')
                val parentParts = parts.dropLast(1)
                val leaf = parts.last()

                when (type) {
                    '5' -> { // directory
                        val parent = resolveParentDir(destCanon, parentParts, rel)
                        val target = File(parent, leaf)
                        deleteIfSymlinkOrFile(target)
                        ensureContained(destCanon, parent, rel)
                        if (!Files.isDirectory(
                                target.toPath(), LinkOption.NOFOLLOW_LINKS,
                            )
                        ) {
                            if (Files.exists(
                                    target.toPath(), LinkOption.NOFOLLOW_LINKS,
                                )
                            ) {
                                throw PackException("cannot create dir $rel")
                            }
                            Files.createDirectory(target.toPath())
                        }
                        dirModes += target to mode
                        skipEntry(input, size)
                    }
                    '0', '\u0000', '7' -> { // regular file
                        if (size > MAX_FILE_BYTES) {
                            throw PackException("tar file too large: $rel ($size)")
                        }
                        bytes += size
                        if (bytes > MAX_EXTRACTED_BYTES) {
                            throw PackException("extracted byte cap exceeded")
                        }
                        val parent = resolveParentDir(destCanon, parentParts, rel)
                        val target = File(parent, leaf)
                        deleteIfSymlinkOrFile(target)
                        ensureContained(destCanon, parent, rel)
                        if (Files.exists(
                                target.toPath(), LinkOption.NOFOLLOW_LINKS,
                            )
                        ) {
                            throw PackException(
                                "tar file target exists and is not a file: $rel"
                            )
                        }
                        writeEntry(input, target, size)
                        applyMode(target, mode)
                        files++
                    }
                    '2' -> { // symlink: target may be guest-absolute
                        skipEntry(input, size)
                        if (rawLink.isEmpty()) { skipped++; continue }
                        val parent = resolveParentDir(destCanon, parentParts, rel)
                        val target = File(parent, leaf)
                        // Never deleteRecursively() here: it follows a
                        // symlinked leaf (or a symlinked child of a
                        // replaced directory) and would delete content
                        // outside the destination.
                        deleteTreeNoFollow(target)
                        ensureContained(destCanon, parent, rel)
                        Files.createSymbolicLink(target.toPath(), File(rawLink).toPath())
                    }
                    '1' -> { // hardlink: materialize as a copy
                        skipEntry(input, size)
                        val linkRel = normalizeEntryPath(rawLink)
                            ?: throw PackException("hardlink escapes destination: $rawLink")
                        val source = File(destCanon, linkRel)
                        if (!source.isFile ||
                            !isInside(destCanon, source.canonicalFile) ||
                            source.canonicalFile == destCanon
                        ) {
                            throw PackException(
                                "hardlink source escapes destination or is missing: $rawLink"
                            )
                        }
                        bytes += source.length()
                        if (bytes > MAX_EXTRACTED_BYTES) {
                            throw PackException("extracted byte cap exceeded")
                        }
                        val parent = resolveParentDir(destCanon, parentParts, rel)
                        val target = File(parent, leaf)
                        deleteIfSymlinkOrFile(target)
                        ensureContained(destCanon, parent, rel)
                        if (Files.exists(
                                target.toPath(), LinkOption.NOFOLLOW_LINKS,
                            )
                        ) {
                            throw PackException(
                                "tar file target exists and is not a file: $rel"
                            )
                        }
                        FileChannel.open(
                            target.toPath(),
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE,
                        ).use { channel ->
                            val out = Channels.newOutputStream(channel)
                            source.inputStream().use { src -> src.copyTo(out) }
                            out.flush()
                            channel.force(true)
                        }
                        applyMode(target, mode)
                        files++
                    }
                    else -> { // device, fifo, etc: PRoot binds host /dev
                        // Creates nothing, but an entry addressed
                        // through a symlinked parent escaping the
                        // destination still aborts the extraction.
                        checkExistingParentInside(destCanon, parentParts, rel)
                        skipEntry(input, size)
                        skipped++
                    }
                }
            }
        }
        // Directory modes last, deepest first, so a read-only dir in
        // the archive cannot block extraction of its own children.
        for ((dir, mode) in dirModes.sortedByDescending { it.first.path.length }) {
            // A later entry may have replaced a component of this
            // path with a symlink; the recorded directory no longer
            // exists at this path, so its mode is moot. Never chmod
            // through the link.
            if (!hasSymlinkComponents(destCanon, dir) &&
                Files.isDirectory(dir.toPath(), LinkOption.NOFOLLOW_LINKS)
            ) {
                applyMode(dir, mode)
            }
        }
        return Stats(entries, files, bytes, skipped)
    }

    /** Normalized relative path, or null if it escapes / is absolute. */
    fun normalizeEntryPath(raw: String): String? {
        var path = raw.trim()
        while (path.startsWith("./")) path = path.removePrefix("./")
        if (path.startsWith("/") || path.contains('\\') ||
            path.contains('\u0000')
        ) {
            return null
        }
        val parts = path.split('/').filter { it.isNotEmpty() && it != "." }
        if (parts.isEmpty() || parts.any { it == ".." }) return null
        return parts.joinToString("/")
    }

    private fun isInside(destCanon: File, file: File): Boolean {
        if (file == destCanon) return true
        val prefix = if (destCanon.path == "/") "/" else destCanon.path + "/"
        return file.path.startsWith(prefix)
    }

    /**
     * Resolve (creating as needed) the parent directory for an
     * entry, one component at a time, without ever following a
     * symlink through a filesystem mutation:
     *  - a missing component is created with a single
     *    createDirectory under the already-verified parent;
     *  - an existing real directory is descended into;
     *  - a symlinked component is traversed only when its
     *    canonical target stays inside the destination, and the
     *    walk continues from that canonical path (so later
     *    components are created at the real location, never
     *    through the link);
     *  - anything else (regular file, fifo, ...) aborts.
     * The previous mkdirs()-then-recheck order created directories
     * outside the destination before the recheck could throw, and
     * directory entries were never rechecked at all.
     */
    private fun resolveParentDir(
        destCanon: File,
        parentParts: List<String>,
        rel: String,
    ): File {
        ensureDestDir(destCanon)
        var current = destCanon
        for (part in parentParts) {
            val next = File(current, part)
            current = when {
                Files.isSymbolicLink(next.toPath()) -> {
                    val canon = next.canonicalFile
                    if (!isInside(destCanon, canon)) {
                        throw PackException(
                            "tar entry parent escapes destination: $rel"
                        )
                    }
                    createCanonicalDir(destCanon, canon, rel)
                }
                Files.isDirectory(next.toPath(), LinkOption.NOFOLLOW_LINKS) -> next
                Files.exists(next.toPath(), LinkOption.NOFOLLOW_LINKS) ->
                    throw PackException(
                        "tar entry parent is not a directory: $rel"
                    )
                else -> {
                    Files.createDirectory(next.toPath())
                    next
                }
            }
        }
        return current
    }

    /**
     * Create a canonical (already symlink-resolved) directory
     * inside the destination component by component. Existing
     * components of a canonical path are real directories; a
     * symlink here means an unresolvable loop, which aborts.
     */
    private fun createCanonicalDir(destCanon: File, canon: File, rel: String): File {
        ensureDestDir(destCanon)
        if (canon == destCanon) return destCanon
        val relPath = destCanon.toPath().relativize(canon.toPath())
        var current = destCanon
        for (i in 0 until relPath.nameCount) {
            val next = File(current, relPath.getName(i).toString())
            current = when {
                Files.isSymbolicLink(next.toPath()) ->
                    throw PackException(
                        "tar entry parent escapes destination: $rel"
                    )
                Files.isDirectory(next.toPath(), LinkOption.NOFOLLOW_LINKS) -> next
                Files.exists(next.toPath(), LinkOption.NOFOLLOW_LINKS) ->
                    throw PackException(
                        "tar entry parent is not a directory: $rel"
                    )
                else -> {
                    Files.createDirectory(next.toPath())
                    next
                }
            }
        }
        return current
    }

    private fun ensureDestDir(destCanon: File) {
        if (Files.isDirectory(destCanon.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            return
        }
        if (Files.exists(destCanon.toPath(), LinkOption.NOFOLLOW_LINKS)) {
            throw PackException(
                "extract destination is not a directory: ${destCanon.path}"
            )
        }
        // The destination itself is caller-chosen (staging under
        // filesDir), not archive-controlled, so creating its
        // missing ancestors here is not an archive path operation.
        Files.createDirectories(destCanon.toPath())
    }

    /** Final containment re-check immediately before a creation. */
    private fun ensureContained(destCanon: File, parent: File, rel: String) {
        if (Files.isSymbolicLink(parent.toPath()) ||
            !isInside(destCanon, parent.canonicalFile)
        ) {
            throw PackException("tar entry parent escapes destination: $rel")
        }
    }

    /**
     * For entries that create nothing: walk existing parent
     * components and abort if a symlinked component escapes.
     * A missing or non-directory component ends the walk, since
     * nothing beneath it can exist.
     */
    private fun checkExistingParentInside(
        destCanon: File,
        parentParts: List<String>,
        rel: String,
    ) {
        var current = destCanon
        for (part in parentParts) {
            val next = File(current, part)
            current = when {
                Files.isSymbolicLink(next.toPath()) -> {
                    val canon = next.canonicalFile
                    if (!isInside(destCanon, canon)) {
                        throw PackException(
                            "tar entry parent escapes destination: $rel"
                        )
                    }
                    canon
                }
                Files.isDirectory(next.toPath(), LinkOption.NOFOLLOW_LINKS) -> next
                else -> return
            }
        }
    }

    private fun hasSymlinkComponents(destCanon: File, dir: File): Boolean {
        val relPath = destCanon.toPath().relativize(dir.toPath())
        var current = destCanon
        for (i in 0 until relPath.nameCount) {
            current = File(current, relPath.getName(i).toString())
            if (Files.isSymbolicLink(current.toPath())) return true
        }
        return false
    }

    private fun deleteIfSymlinkOrFile(target: File) {
        if (Files.isSymbolicLink(target.toPath()) ||
            Files.isRegularFile(target.toPath(), LinkOption.NOFOLLOW_LINKS)
        ) {
            Files.delete(target.toPath())
        }
    }

    /**
     * Delete a leaf (or a real directory tree) without following
     * any symlink: symlinked children are unlinked, never
     * descended into. Iterative, so archive-deep trees cannot
     * overflow the stack.
     */
    private fun deleteTreeNoFollow(target: File) {
        if (!Files.exists(target.toPath(), LinkOption.NOFOLLOW_LINKS)) return
        val stack = mutableListOf(target)
        val dirs = mutableListOf<File>()
        while (stack.isNotEmpty()) {
            val current = stack.removeAt(stack.lastIndex)
            if (Files.isDirectory(current.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                dirs += current
                current.listFiles()?.forEach { stack += it }
            } else {
                Files.delete(current.toPath())
            }
        }
        for (dir in dirs.asReversed()) {
            Files.delete(dir.toPath())
        }
    }

    private fun applyMode(file: File, mode: Int) {
        if (mode == 0) return
        try {
            file.setReadable(mode and 0b100_000_000 != 0, true)
            file.setWritable(mode and 0b010_000_000 != 0, true)
            file.setExecutable(mode and 0b001_000_000 != 0, true)
        } catch (_: Exception) {
            // Best effort: app storage modes are advisory for the guest.
        }
    }

    private fun field(header: ByteArray, offset: Int, length: Int): String {
        val end = (offset until offset + length)
            .firstOrNull { header[it] == 0.toByte() } ?: (offset + length)
        return String(header, offset, end - offset, Charsets.UTF_8).trim()
    }

    private fun octal(header: ByteArray, offset: Int, length: Int): Long {
        // Base-256 (binary) size encoding sets the high bit; Ubuntu
        // base entries are far below that threshold, refuse rather
        // than misparse.
        if (header[offset].toInt() and 0x80 != 0) {
            throw PackException("tar base-256 numeric field unsupported")
        }
        val text = field(header, offset, length).trim()
        if (text.isEmpty()) return 0
        return text.toLongOrNull(8)
            ?: throw PackException("tar numeric field not octal: $text")
    }

    private fun parsePax(data: ByteArray): Map<String, String> {
        val out = mutableMapOf<String, String>()
        var i = 0
        while (i < data.size) {
            val space = (i until data.size).firstOrNull { data[it] == ' '.code.toByte() }
                ?: break
            val len = String(data, i, space - i, Charsets.UTF_8).toIntOrNull() ?: break
            if (len <= space - i + 2 || i + len > data.size) break
            val record = String(data, space + 1, i + len - space - 2, Charsets.UTF_8)
            val eq = record.indexOf('=')
            if (eq > 0) out[record.substring(0, eq)] = record.substring(eq + 1)
            i += len
        }
        return out
    }

    private fun readFully(input: InputStream, buf: ByteArray): Boolean {
        var read = 0
        while (read < buf.size) {
            val n = input.read(buf, read, buf.size - read)
            if (n < 0) return read > 0 && throw PackException("truncated tar header")
            read += n
        }
        return true
    }

    private fun padded(size: Long): Long = ((size + 511) / 512) * 512

    private fun readEntryBytes(input: InputStream, size: Long): ByteArray {
        if (size > 1024 * 1024) throw PackException("tar metadata entry too large: $size")
        val data = ByteArray(size.toInt())
        var read = 0
        while (read < data.size) {
            val n = input.read(data, read, data.size - read)
            if (n < 0) throw PackException("truncated tar entry")
            read += n
        }
        skipBytes(input, padded(size) - size)
        return data
    }

    private fun writeEntry(input: InputStream, target: File, size: Long) {
        var remaining = size
        val buf = ByteArray(64 * 1024)
        // CREATE_NEW refuses to open through an existing leaf,
        // including a dangling symlink, instead of following it.
        FileChannel.open(
            target.toPath(),
            StandardOpenOption.CREATE_NEW,
            StandardOpenOption.WRITE,
        ).use { channel ->
            val out = Channels.newOutputStream(channel)
            while (remaining > 0) {
                val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
                if (n < 0) throw PackException("truncated tar file ${target.name}")
                out.write(buf, 0, n)
                remaining -= n
            }
            out.flush()
            channel.force(true)
        }
        skipBytes(input, padded(size) - size)
    }

    private fun skipEntry(input: InputStream, size: Long) = skipBytes(input, padded(size))

    private fun skipBytes(input: InputStream, count: Long) {
        var remaining = count
        val buf = ByteArray(8192)
        while (remaining > 0) {
            val n = input.read(buf, 0, minOf(buf.size.toLong(), remaining).toInt())
            if (n < 0) throw PackException("truncated tar stream")
            remaining -= n
        }
    }
}
