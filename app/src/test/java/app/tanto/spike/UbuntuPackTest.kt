package app.tanto.spike

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.GZIPOutputStream

// Slice 3 gates, JVM side: pin shape, resume/hash/atomic-swap/
// rollback semantics, tar extraction safety, PRoot argv purity,
// bootstrap script idempotence. On-device gates (cold bootstrap
// time/disk, wipe -> re-bootstrap, phantom tree) are listed in
// docs/SLICE3_UBUNTU_PACK.md and are NOT proven here.
class UbuntuPackTest {

    // ---- pin ----

    @Test fun pinIsWellFormedAndSizeShownBeforeFetch() {
        val m = UbuntuPackPin.MANIFEST
        assertTrue(m.url.startsWith("https://cdimage.ubuntu.com/ubuntu-base/"))
        assertTrue(m.url.endsWith(m.fileName))
        assertTrue(m.sha256.matches(Regex("[0-9a-f]{64}")))
        assertTrue(m.sizeBytes > 0)
        // Size label carries both the rounded and exact size.
        assertTrue(m.sizeLabel().contains("MiB"))
        assertTrue(m.sizeLabel().contains("bytes"))
    }

    @Test fun rangeAndContentRangeParsing() {
        assertEquals(null, PackPolicy.rangeHeader(0))
        assertEquals("bytes=42-", PackPolicy.rangeHeader(42))
        assertEquals(42L, PackPolicy.contentRangeStart("bytes 42-99/100"))
        assertEquals(100L, PackPolicy.contentRangeTotal("bytes 42-99/100"))
        assertEquals(null, PackPolicy.contentRangeTotal("bytes 42-99/*"))
        assertEquals(null, PackPolicy.contentRangeStart("nonsense"))
        assertEquals(null, PackPolicy.contentRangeStart(null))
    }

    @Test fun diskPreflightDemandsDownloadPlusHeadroom() {
        val total = 1_000L
        assertFalse(PackPolicy.diskPreflightOk(total, 0, total))
        assertTrue(
            PackPolicy.diskPreflightOk(
                total + PackPolicy.EXTRACT_HEADROOM_BYTES, 0, total,
            )
        )
        // Resuming near-complete needs only the remainder + headroom.
        assertTrue(
            PackPolicy.diskPreflightOk(
                PackPolicy.EXTRACT_HEADROOM_BYTES, total, total,
            )
        )
    }

    // ---- download / resume / hash ----

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun manifestFor(bytes: ByteArray) = PackManifest(
        id = "test-pack",
        fileName = "test.tar.gz",
        url = "https://example.invalid/test.tar.gz",
        sha256 = sha256(bytes),
        sizeBytes = bytes.size.toLong(),
        sha256SumsUrl = "https://example.invalid/SHA256SUMS",
    )

    private fun installer(
        dir: File,
        manifest: PackManifest,
        open: (String, String?) -> DownloadResponse,
    ) = UbuntuPackInstaller(
        layout = PackLayout(dir, manifest),
        manifest = manifest,
        openDownload = open,
        usableSpace = { Long.MAX_VALUE / 2 },
    )

    @Test fun resumeAppendsOn206AndVerifiesHash() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val payload = ByteArray(1_000) { (it % 251).toByte() }
            val manifest = manifestFor(payload)
            val layout = PackLayout(dir, manifest)
            layout.ensureHostDirs()
            // Interrupted earlier attempt left a 400-byte prefix.
            File(dir, "pack/test.tar.gz.part").writeBytes(payload.copyOf(400))

            var sawRange: String? = null
            val inst = installer(dir, manifest) { _, range ->
                sawRange = range
                DownloadResponse(
                    206, "bytes 400-999/1000",
                    ByteArrayInputStream(payload.copyOfRange(400, 1000)),
                )
            }
            val archive = inst.download()
            assertEquals("bytes=400-", sawRange)
            assertTrue(archive.readBytes().contentEquals(payload))
            assertFalse(File(dir, "pack/test.tar.gz.part").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun serverIgnoringRangeRestartsInsteadOfAppending() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val payload = ByteArray(500) { 7 }
            val manifest = manifestFor(payload)
            PackLayout(dir, manifest).ensureHostDirs()
            File(dir, "pack/test.tar.gz.part").writeBytes(ByteArray(400) { 9 })

            val inst = installer(dir, manifest) { _, _ ->
                DownloadResponse(200, null, ByteArrayInputStream(payload))
            }
            val archive = inst.download()
            assertEquals(500L, archive.length())
            assertTrue(archive.readBytes().contentEquals(payload))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun incompleteDownloadKeepsPartForResume() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val payload = ByteArray(1_000) { 3 }
            val manifest = manifestFor(payload)
            val inst = installer(dir, manifest) { _, _ ->
                DownloadResponse(
                    200, null, ByteArrayInputStream(payload.copyOf(300)),
                )
            }
            try {
                inst.download()
                fail("expected incomplete-download failure")
            } catch (e: PackException) {
                assertTrue(e.message!!.contains("incomplete"))
            }
            assertEquals(300L, File(dir, "pack/test.tar.gz.part").length())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun hashMismatchDeletesPartAndLeavesRootfsUntouched() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val payload = ByteArray(400) { 1 }
            val corrupt = ByteArray(400) { 2 }
            val manifest = manifestFor(payload)
            val layout = PackLayout(dir, manifest)
            layout.ensureHostDirs()
            // A prior installed rootfs must survive a corrupt pack.
            layout.rootfs.mkdirs()
            File(layout.rootfs, UbuntuPackInstaller.MARKER_NAME)
                .writeText("id=prior-pack\n")
            File(layout.rootfs, "keep.txt").writeText("keep")

            val inst = installer(dir, manifest) { _, _ ->
                DownloadResponse(200, null, ByteArrayInputStream(corrupt))
            }
            try {
                inst.download()
                fail("expected sha256 mismatch")
            } catch (e: PackException) {
                assertTrue(e.message!!.contains("sha256 mismatch"))
            }
            assertFalse(File(dir, "pack/test.tar.gz.part").exists())
            assertEquals("keep", File(layout.rootfs, "keep.txt").readText())
            assertEquals("prior-pack", inst.status().installedId)
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun oversizePartIsDiscardedBeforeFetch() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val payload = ByteArray(100) { 5 }
            val manifest = manifestFor(payload)
            PackLayout(dir, manifest).ensureHostDirs()
            File(dir, "pack/test.tar.gz.part").writeBytes(ByteArray(150) { 5 })
            var sawRange: String? = "unset"
            val inst = installer(dir, manifest) { _, range ->
                sawRange = range
                DownloadResponse(200, null, ByteArrayInputStream(payload))
            }
            inst.download()
            assertEquals(null, sawRange)
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- extraction + swap + rollback ----

    /** Minimal ustar writer for test archives. */
    private fun tarGz(entries: List<Triple<String, ByteArray, Char>>): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { gz ->
            for ((name, data, type) in entries) {
                val header = ByteArray(512)
                fun put(offset: Int, text: String) {
                    val b = text.toByteArray(Charsets.UTF_8)
                    b.copyInto(header, offset, 0, minOf(b.size, 100))
                }
                fun octal(offset: Int, length: Int, value: Long) {
                    val text = value.toString(8).padStart(length - 1, '0') + "\u0000"
                    text.toByteArray(Charsets.UTF_8).copyInto(header, offset)
                }
                put(0, name)
                octal(100, 8, 0b111_101_101) // 0755
                octal(124, 12, data.size.toLong())
                header[156] = type.code.toByte()
                if (type == '2' || type == '1') {
                    // Link target rides in the data slot of the triple
                    // for test brevity; real entries carry no body.
                    put(157, String(data, Charsets.UTF_8))
                    octal(124, 12, 0)
                }
                put(257, "ustar")
                // Checksum: sum with the checksum field as spaces.
                for (i in 148 until 156) header[i] = ' '.code.toByte()
                octal(148, 8, header.sumOf { it.toInt() and 0xFF }.toLong())
                gz.write(header)
                if (type != '2' && type != '1') {
                    gz.write(data)
                    val pad = (512 - data.size % 512) % 512
                    gz.write(ByteArray(pad))
                }
            }
            gz.write(ByteArray(1024))
        }
        return out.toByteArray()
    }

    private fun rootfsTar(marker: String): ByteArray = tarGz(
        listOf(
            Triple("./etc/", ByteArray(0), '5'),
            Triple("./etc/os-release", "ID=ubuntu\n".toByteArray(), '0'),
            Triple("./usr/bin/sh", "#!/bin/sh\n".toByteArray(), '0'),
            Triple("./bin/sh", "../usr/bin/sh".toByteArray(), '2'),
            Triple("./etc/marker", marker.toByteArray(), '0'),
        )
    )

    @Test fun installSwapsAtomicallyAndRollbackIsReversible() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val v1 = rootfsTar("v1")
            val layout = PackLayout(dir, manifestFor(rootfsTar("v1")))
            layout.ensureHostDirs()
            // State outside the rootfs must survive every swap.
            File(layout.guestState, "daemon-state.txt").writeText("state")

            var manifest = manifestFor(v1)
            val inst1 = installer(dir, manifest) { _, _ ->
                fail("install must not download"); throw AssertionError()
            }
            inst1.layout.archiveFile.writeBytes(v1)
            val status1 = inst1.install()
            assertEquals("test-pack", status1.installedId)
            assertEquals("v1", File(layout.rootfs, "etc/marker").readText())
            assertFalse(status1.hasPrevious)

            // Second install: prior rootfs becomes the rollback slot.
            val v2 = rootfsTar("v2")
            manifest = manifestFor(v2)
            val inst2 = installer(dir, manifest) { _, _ -> throw AssertionError() }
            inst2.layout.archiveFile.writeBytes(v2)
            val status2 = inst2.install()
            assertTrue(status2.hasPrevious)
            assertEquals("v2", File(layout.rootfs, "etc/marker").readText())
            assertEquals("v1", File(layout.previousRootfs, "etc/marker").readText())

            inst2.rollback()
            assertEquals("v1", File(layout.rootfs, "etc/marker").readText())
            assertEquals("v2", File(layout.previousRootfs, "etc/marker").readText())
            // Rollback again undoes the rollback.
            inst2.rollback()
            assertEquals("v2", File(layout.rootfs, "etc/marker").readText())
            assertEquals(
                "state", File(layout.guestState, "daemon-state.txt").readText(),
            )
            assertFalse(layout.stagingRootfs.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun extractionRejectsTraversalAndAbsolutePaths() {
        val dir = Files.createTempDirectory("tanto-tar").toFile()
        try {
            assertEquals(null, TarGzExtractor.normalizeEntryPath("../evil"))
            assertEquals(null, TarGzExtractor.normalizeEntryPath("/etc/passwd"))
            assertEquals(null, TarGzExtractor.normalizeEntryPath("a/../../evil"))
            assertEquals("etc/os-release", TarGzExtractor.normalizeEntryPath("./etc/os-release"))

            val evil = tarGz(listOf(Triple("../evil.txt", "x".toByteArray(), '0')))
            val archive = File(dir, "evil.tar.gz").apply { writeBytes(evil) }
            val dest = File(dir, "dest").apply { mkdirs() }
            try {
                TarGzExtractor.extract(archive, dest)
                fail("expected traversal rejection")
            } catch (e: PackException) {
                assertTrue(e.message!!.contains("escapes"))
            }
            assertFalse(File(dir, "evil.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun symlinkedParentCannotRedirectWritesOutside() {
        val dir = Files.createTempDirectory("tanto-tar").toFile()
        try {
            val outside = File(dir, "outside").apply { mkdirs() }
            val archive = File(dir, "a.tar.gz").apply {
                writeBytes(
                    tarGz(
                        listOf(
                            Triple("./link", outside.absolutePath.toByteArray(), '2'),
                            Triple("./link/evil.txt", "x".toByteArray(), '0'),
                        )
                    )
                )
            }
            val dest = File(dir, "dest").apply { mkdirs() }
            try {
                TarGzExtractor.extract(archive, dest)
                fail("expected symlinked-parent rejection")
            } catch (e: PackException) {
                assertTrue(e.message!!.contains("escapes"))
            }
            assertFalse(File(outside, "evil.txt").exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test fun installRefusesUnverifiedArchive() {
        val dir = Files.createTempDirectory("tanto-pack").toFile()
        try {
            val manifest = manifestFor(rootfsTar("v1"))
            val layout = PackLayout(dir, manifest)
            layout.ensureHostDirs()
            layout.archiveFile.writeBytes(rootfsTar("tampered"))
            val inst = installer(dir, manifest) { _, _ -> throw AssertionError() }
            try {
                inst.install()
                fail("expected install refusal")
            } catch (e: PackException) {
                assertTrue(e.message!!.contains("hash mismatch"))
            }
            assertFalse(layout.rootfs.exists())
        } finally {
            dir.deleteRecursively()
        }
    }

    // ---- PRoot argv ----

    private fun prootPaths(loader: Boolean = true): ProotPaths {
        val base = File("/data/app/files")
        return ProotPaths(
            proot = File("/data/app/lib/libproot.so"),
            loader = if (loader) File("/data/app/lib/libproot-loader.so") else null,
            rootfs = File(base, "rootfs"),
            home = File(base, "home"),
            workspaces = File(base, "workspaces"),
            guestState = File(base, "guest-state"),
            tmp = File(base, "guest-state/tmp"),
            cache = File(base, "guest-state/cache"),
        )
    }

    @Test fun prootArgvBindsStateOutsideRootfs() {
        val cmd = ProotArgv.build(prootPaths(), listOf("/bin/sh", "-c", "id"))
        assertEquals("/data/app/lib/libproot.so", cmd.argv.first())
        assertTrue(cmd.argv.containsAll(listOf("-0", "-r", "/data/app/files/rootfs")))
        // Single-tree lifetime: leader exit kills remaining tracees.
        assertTrue(cmd.argv.contains("--kill-on-exit"))
        for (bind in listOf(
            "/data/app/files/home:/root",
            "/data/app/files/workspaces:/workspaces",
            "/data/app/files/guest-state:/state",
            "/data/app/files/guest-state/tmp:/tmp",
            "/data/app/files/guest-state/cache:/root/.cache",
            "/dev", "/proc", "/sys",
        )) {
            assertTrue("missing bind $bind in ${cmd.argv}", cmd.argv.contains(bind))
        }
        // The host-only SupervisorStore dir is never guest-visible.
        assertFalse(
            "supervisor state must not be bound: ${cmd.argv}",
            cmd.argv.any { it.startsWith("/data/app/files/state") },
        )
        // Guest command rides after --, untouched.
        val sep = cmd.argv.indexOf("--")
        assertEquals(listOf("/bin/sh", "-c", "id"), cmd.argv.drop(sep + 1))
        assertEquals("/root", cmd.env["HOME"])
        assertEquals("/tmp", cmd.env["TMPDIR"])
        assertEquals("/data/app/files/guest-state/tmp", cmd.env["PROOT_TMP_DIR"])
        assertEquals("/data/app/lib/libproot-loader.so", cmd.env["PROOT_LOADER"])
    }

    @Test fun prootArgvOmitsLoaderWhenAbsentAndValidatesInput() {
        val cmd = ProotArgv.build(prootPaths(loader = false), listOf("/bin/true"))
        assertFalse(cmd.env.containsKey("PROOT_LOADER"))
        try {
            ProotArgv.build(prootPaths(), emptyList())
            fail("empty guest command must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("empty"))
        }
        try {
            ProotArgv.build(prootPaths(), listOf("relative/sh"))
            fail("relative guest command must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("absolute"))
        }
    }

    // ---- bootstrap script ----

    @Test fun bootstrapScriptIsIdempotentAndMarkerLast() {
        val script = BootstrapScript.script("ubuntu-base-24.04.5-arm64")
        assertTrue(script.startsWith("#!/bin/sh"))
        assertTrue(script.contains("set -eu"))
        // Creates every dir the daemon assumes.
        for (dir in listOf("/root/.cache", "/workspaces", "/state", "/tmp")) {
            assertTrue("missing mkdir $dir", script.contains(dir))
        }
        // dpkg self-repair preamble, no package installation, no daemon.
        assertTrue(script.contains("dpkg --configure -a"))
        assertFalse(script.contains("apt-get install"))
        assertFalse(script.contains("exec "))
        // DNS is owner policy, never a hardcoded public resolver:
        // bootstrap must not write resolv.conf at all.
        assertFalse(script.contains("nameserver"))
        assertFalse(script.contains("1.1.1.1"))
        assertFalse(script.contains("> /etc/resolv.conf"))
        // Marker written via rename, after the repair steps.
        val markerAt = script.indexOf("mv /state/")
        assertTrue(markerAt > script.indexOf("dpkg --configure -a"))
        assertTrue(script.contains(BootstrapScript.MARKER_NAME))
        // Generation is deterministic: same input, same script.
        assertEquals(script, BootstrapScript.script("ubuntu-base-24.04.5-arm64"))
        assertEquals(
            listOf("/bin/sh", BootstrapScript.GUEST_SCRIPT_PATH),
            BootstrapScript.guestCommand(),
        )
    }

    @Test fun bootstrapMarkerParsingAndPackIdValidation() {
        val id = "ubuntu-base-24.04.5-arm64"
        assertTrue(
            BootstrapScript.isDone("pack=$id\nversion=${BootstrapScript.VERSION}\n", id)
        )
        assertFalse(BootstrapScript.isDone("pack=other\nversion=1\n", id))
        assertFalse(BootstrapScript.isDone(null, id))
        assertFalse(BootstrapScript.isDone("", id))
        try {
            BootstrapScript.script("evil; rm -rf /")
            fail("shell-unsafe pack id must be refused")
        } catch (e: IllegalArgumentException) {
            assertTrue(e.message!!.contains("shell-safe"))
        }
    }
}
