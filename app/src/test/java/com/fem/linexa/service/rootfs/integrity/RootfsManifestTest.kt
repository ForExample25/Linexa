package com.fem.linexa.service.rootfs.integrity

import java.io.File
import java.nio.file.Files
import java.nio.file.Paths
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Manifest v1 generation: determinism, ownership categories, bounded hashing,
 * symlinks, hard links, and special files.
 */
class RootfsManifestTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var rootfs: File

    @Before
    fun setUp() {
        rootfs = temporary.newFolder("rootfs")
    }

    @Test
    fun `generation is deterministic for identical inputs`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeGuestFile(rootfs, "etc/linexa/config", "managed=1\n")
        writeGuestFile(rootfs, "home/user/notes.txt", "user data\n")
        writeGuestFile(rootfs, "tmp/scratch", "runtime\n")
        writeGuestFile(rootfs, "usr/bin/tool", "payload\n")

        val generator = RootfsManifestGenerator(
            clock = { 1_700_000_000_000L },
            createdBy = "test"
        )
        val request = RootfsManifestGenerator.Request(
            workspaceId = "ws-1",
            rootfs = rootfs,
            generationId = "gen-fixed",
            distribution = testDistribution(),
            provenance = testProvenance(),
            policy = genericPolicy("etc/passwd")
        )
        val first = generator.generate(request)
        val second = generator.generate(request)
        assertTrue(first is RootfsManifestGenerator.Result.Success)
        assertTrue(second is RootfsManifestGenerator.Result.Success)
        val a = (first as RootfsManifestGenerator.Result.Success).manifest
        val b = (second as RootfsManifestGenerator.Result.Success).manifest

        assertArrayEquals(RootfsManifestCodec.encode(a), RootfsManifestCodec.encode(b))
        assertEquals(a.manifestId, b.manifestId)
        assertEquals("linexa.rootfs.manifest", a.schema)
        assertEquals(1, a.schemaVersion)
        assertEquals("gen-fixed", a.generationId)
        assertEquals("ws-1", a.workspaceId)
        assertEquals("sha256", a.manifestAlgorithm)
    }

    @Test
    fun `ownership categories separate managed, baseline, user, runtime, and excluded`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeGuestFile(rootfs, "etc/linexa/config", "managed=1\n")
        writeGuestFile(rootfs, "home/user/notes.txt", "user data\n")
        writeGuestFile(rootfs, "tmp/scratch", "runtime\n")
        writeGuestFile(rootfs, "usr/bin/tool", "payload\n")

        val result = generate()
        val manifest = result.manifest
        val byPath = manifest.baseline.entries.associateBy { it.path }

        assertEquals(FileCategory.LINEXA_MANAGED, byPath.getValue("etc/passwd").category)
        assertTrue(byPath.getValue("etc/passwd").contentHashed)
        assertNotNull(byPath.getValue("etc/passwd").sha256)
        assertEquals(FileCategory.LINEXA_MANAGED, byPath.getValue("etc/linexa/config").category)
        assertEquals(FileCategory.SYSTEM_BASELINE, byPath.getValue("etc").category)
        assertEquals(FileCategory.USER_DATA, byPath.getValue("home").category)
        assertEquals(FileCategory.MUTABLE_RUNTIME, byPath.getValue("tmp").category)

        assertFalse(byPath.containsKey("home/user/notes.txt"))
        assertFalse(byPath.containsKey("tmp/scratch"))
        assertFalse(byPath.containsKey("usr/bin/tool"))
        assertTrue(manifest.baseline.exclusions.any { it.path == "home" })
        assertTrue(manifest.baseline.exclusions.any { it.path == "tmp" })
        assertTrue(manifest.baseline.coverageComplete)
        assertTrue(manifest.validation.coverageComplete)
        assertEquals(
            RootfsManifestCodec.policySha256(manifest.ownershipPolicy),
            manifest.validation.ownershipPolicySha256
        )
    }

    @Test
    fun `symlink target is recorded and never followed for hashing`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        Files.createSymbolicLink(
            File(rootfs, "etc/alternatives-passwd").toPath(),
            Paths.get("passwd")
        )

        val entry = generate().manifest.baseline.entries
            .single { it.path == "etc/alternatives-passwd" }
        assertEquals(EntryType.SYMLINK, entry.type)
        assertEquals("passwd", entry.linkTarget)
        assertNull(entry.sha256)
        assertFalse(entry.contentHashed)
    }

    @Test
    fun `external symlink is recorded as a warning`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        Files.createSymbolicLink(
            File(rootfs, "etc/escape").toPath(),
            Paths.get("../../../../../../etc/hostname")
        )

        val result = generate()
        assertTrue(result.warnings.any { it.contains("etc/escape") })
        val entry = result.manifest.baseline.entries.single { it.path == "etc/escape" }
        assertTrue(entry.note.orEmpty().contains("unsafe target"))
    }

    @Test
    fun `hard links share one content digest and one deterministic group`() {
        writeGuestFile(rootfs, "etc/a", "shared\n")
        val linked = try {
            Files.createLink(File(rootfs, "etc/b").toPath(), File(rootfs, "etc/a").toPath())
            true
        } catch (_: Exception) {
            false
        }
        assumeTrue(
            "hard links are denied by this host filesystem (Android app data)",
            linked
        )

        val entries = generate().manifest.baseline.entries
        val a = entries.single { it.path == "etc/a" }
        val b = entries.single { it.path == "etc/b" }
        assertEquals(EntryType.HARD_LINK, a.type)
        assertEquals(EntryType.HARD_LINK, b.type)
        assertNotNull(a.hardLinkGroup)
        assertEquals(a.hardLinkGroup, b.hardLinkGroup)
        assertEquals(a.sha256, b.sha256)
        assertTrue(a.contentHashed)
        assertTrue(b.contentHashed)
    }

    @Test
    fun `codec requires a group on every hard link entry`() {
        writeGuestFile(rootfs, "etc/passwd", "root\n")
        val manifest = generate().manifest
        val forged = manifest.copy(
            baseline = manifest.baseline.copy(
                entries = manifest.baseline.entries.map { entry ->
                    if (entry.path == "etc/passwd") {
                        entry.copy(type = EntryType.HARD_LINK, hardLinkGroup = null)
                    } else {
                        entry
                    }
                }
            )
        )
        val decoded = RootfsManifestCodec.decode(RootfsManifestCodec.encode(forged))
        assertTrue(decoded is RootfsManifestCodec.DecodeResult.Invalid)
        assertTrue(
            (decoded as RootfsManifestCodec.DecodeResult.Invalid).reason.contains("hard link")
        )
    }

    @Test
    fun `special files are excluded instead of hashed`() {
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        val fifo = File(rootfs, "etc/runtime.fifo")
        assumeTrue("mkfifo is unavailable", createFifo(fifo))

        val manifest = generate().manifest
        assertTrue(manifest.baseline.exclusions.any { it.path == "etc/runtime.fifo" })
        assertFalse(manifest.baseline.entries.any { it.path == "etc/runtime.fifo" })
    }

    @Test
    fun `files above the hash limit are metadata-only and incomplete`() {
        val policy = genericPolicy().copy(maxHashedFileBytes = 4L)
        writeGuestFile(rootfs, "etc/large", "0123456789")
        val result = generate(policy)
        val entry = result.manifest.baseline.entries.single { it.path == "etc/large" }
        assertFalse(entry.contentHashed)
        assertNull(entry.sha256)
        assertFalse(result.manifest.baseline.coverageComplete)
        assertTrue(result.warnings.any { it.contains("etc/large") })
    }

    @Test
    fun `codec rejects a newer schema and unsafe entry paths`() {
        writeGuestFile(rootfs, "etc/passwd", "root\n")
        val bytes = RootfsManifestCodec.encode(generate().manifest)
        val unsupported = String(bytes).replace("\"schemaVersion\": 1", "\"schemaVersion\": 2")
        val result = RootfsManifestCodec.decode(unsupported.toByteArray())
        assertTrue(result is RootfsManifestCodec.DecodeResult.Unsupported)

        val unsafe = String(bytes).replace("\"path\": \"etc\"", "\"path\": \"../etc\"")
        val invalid = RootfsManifestCodec.decode(unsafe.toByteArray())
        assertTrue(invalid is RootfsManifestCodec.DecodeResult.Invalid)
    }

    private fun generate(
        policy: OwnershipPolicy = genericPolicy("etc/passwd")
    ): RootfsManifestGenerator.Result.Success {
        val generator = RootfsManifestGenerator(clock = { 1_700_000_000_000L }, createdBy = "test")
        val result = generator.generate(
            RootfsManifestGenerator.Request(
                workspaceId = "ws-1",
                rootfs = rootfs,
                generationId = "gen-fixed",
                distribution = testDistribution(),
                provenance = testProvenance(),
                policy = policy
            )
        )
        assertTrue("generation failed: $result", result is RootfsManifestGenerator.Result.Success)
        return result as RootfsManifestGenerator.Result.Success
    }

    private fun createFifo(file: File): Boolean = try {
        file.parentFile?.mkdirs()
        val process = ProcessBuilder("mkfifo", file.absolutePath)
            .redirectErrorStream(true)
            .start()
        process.waitFor() == 0
    } catch (_: Exception) {
        false
    }
}
