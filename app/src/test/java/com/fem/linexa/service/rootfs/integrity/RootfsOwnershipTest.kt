package com.fem.linexa.service.rootfs.integrity

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Debian/Ubuntu ownership integration: package payloads are delegated to the
 * dpkg database, and a legitimate database change is informational.
 */
class RootfsOwnershipTest {

    @get:Rule
    val temporary = TemporaryFolder()

    private lateinit var rootfs: File

    @Before
    fun setUp() {
        rootfs = temporary.newFolder("rootfs")
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/sh\n")
        writeGuestFile(rootfs, "etc/pkg.conf", "enabled=1\n")
        writeGuestFile(rootfs, "usr/bin/pkgtool", "payload-v1\n")
        writeGuestFile(rootfs, "usr/bin/other", "other-v1\n")
        writeGuestFile(rootfs, "home/user/notes", "user\n")
        writeStatus(installed = listOf("pkg", "other"))
        writeList("pkg", listOf("/usr/bin/pkgtool", "/etc/pkg.conf"))
        writeList("other", listOf("/usr/bin/other"))
    }

    @Test
    fun `dpkg index reports ownership and a complete fingerprint`() {
        val index = DpkgOwnershipIndex.load(rootfs)
        assertNotNull(index)
        index!!
        assertTrue(index.owns("usr/bin/pkgtool"))
        assertTrue(index.owns("etc/pkg.conf"))
        assertFalse(index.owns("etc/passwd"))
        assertEquals(2, index.packageCount)
        assertEquals(2, index.installedPackageCount)
        assertEquals(2, index.listFileCount)
        assertEquals(0, index.missingListFiles)
        assertTrue(index.complete)
        assertNotNull(index.statusSha256)
        assertNotNull(index.infoIndexSha256)
        assertEquals(2, index.fingerprint().installedPackageCount)
    }

    @Test
    fun `classifier gives package ownership priority over the etc baseline`() {
        val index = DpkgOwnershipIndex.load(rootfs)!!
        val classifier = RootfsOwnershipClassifier(OwnershipPolicy.debianDefault(), index)

        assertEquals(
            FileCategory.PACKAGE_MANAGED,
            classifier.classify("usr/bin/pkgtool", EntryType.FILE).category
        )
        assertEquals(
            FileCategory.PACKAGE_MANAGED,
            classifier.classify("etc/pkg.conf", EntryType.FILE).category
        )
        assertEquals(
            FileCategory.LINEXA_MANAGED,
            classifier.classify("etc/passwd", EntryType.FILE).category
        )
        assertEquals(
            FileCategory.USER_DATA,
            classifier.classify("home/user/notes", EntryType.FILE).category
        )
    }

    /**
     * the runtime's network provisioner rewrites `/etc/hosts`
     * on every workspace start, so it cannot be part of the install-time
     * managed digest baseline. It stays observed as mutable runtime state
     * (type/symlink containment still checked).
     */
    @Test
    fun `runtime-rewritten hosts file is mutable, not a managed baseline path`() {
        val policy = OwnershipPolicy.debianDefault()
        val classifier = RootfsOwnershipClassifier(policy, DpkgOwnershipIndex.load(rootfs))

        assertEquals(
            FileCategory.MUTABLE_RUNTIME,
            classifier.classify("etc/hosts", EntryType.FILE).category
        )
        assertFalse("etc/hosts must not be linexa-managed", "etc/hosts" in policy.linexaManagedPaths)
        assertTrue("etc/hosts must be mutable runtime state", "etc/hosts" in policy.mutableRuntimeRoots)
        assertEquals("policy semantics changed; version must move with it", 2, policy.policyVersion)
    }

    /**
     * Alpine has no dpkg database, so capturing it with the
     * Debian policy made every verification INCOMPLETE. The installed rootfs
     * itself selects the policy.
     */
    @Test
    fun `installed rootfs chooses the dpkg policy only when a dpkg database exists`() {
        val debianRootfs = temporary.newFolder("debian-rootfs")
        File(debianRootfs, "var/lib/dpkg").mkdirs()
        val alpineRootfs = temporary.newFolder("alpine-rootfs")
        File(alpineRootfs, "lib/apk/db").mkdirs()

        assertEquals(PackageManagerKind.DPKG, OwnershipPolicy.forRootfs(debianRootfs).packageManager)
        assertEquals(PackageManagerKind.NONE, OwnershipPolicy.forRootfs(alpineRootfs).packageManager)
    }

    @Test
    fun `package database change is informational and does not corrupt the rootfs`() {
        val manager = RootfsIntegrityManager(temporary.newFolder("ws"))
        val capture = manager.captureInstalled(
            workspaceId = "ws-1",
            rootfs = rootfs,
            distribution = testDistribution(),
            provenance = testProvenance(),
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)
        val manifest = manager.store.readManifest()
        assertTrue(manifest is RootfsIntegrityStore.ManifestRead.Valid)
        val fingerprint = (manifest as RootfsIntegrityStore.ManifestRead.Valid)
            .manifest.baseline.packageDatabase
        assertNotNull(fingerprint)
        assertTrue(fingerprint!!.complete)

        // A package payload change alone is not part of the bounded baseline.
        writeGuestFile(rootfs, "usr/bin/pkgtool", "payload-v2\n")
        var verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)

        // A legitimate dpkg database change is recorded as INFO, not corruption.
        writeGuestFile(rootfs, "usr/bin/new", "new-v1\n")
        writeList("new", listOf("/usr/bin/new"))
        writeStatus(installed = listOf("pkg", "other", "new"))
        verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(verification.packageDatabaseChanged)
        assertTrue(DifferenceKind.PACKAGE_DATABASE_CHANGED in verification.kinds())

        // A Linexa-managed file is still verified independently.
        writeGuestFile(rootfs, "etc/passwd", "root:x:0:0:root:/root:/bin/bash\n")
        verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertTrue(verification.paths(DifferenceKind.MODIFIED_MANAGED_FILE).contains("etc/passwd"))
    }

    @Test
    fun `package removal type and permission changes are not corruption when dpkg changed`() {
        val manager = RootfsIntegrityManager(temporary.newFolder("ws"))
        val capture = manager.captureInstalled(
            workspaceId = "ws-1",
            rootfs = rootfs,
            distribution = testDistribution(),
            provenance = testProvenance(),
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)

        // Simulate a legitimate package operation: the dpkg database changes
        // (a package is installed) and an already-owned /etc file is removed.
        writeGuestFile(rootfs, "usr/bin/new", "new-v1\n")
        writeList("new", listOf("/usr/bin/new"))
        writeStatus(installed = listOf("pkg", "other", "new"))
        assertTrue(File(rootfs, "etc/pkg.conf").delete())

        var verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(verification.packageDatabaseChanged)
        assertTrue(DifferenceKind.MISSING_MANAGED_FILE !in verification.kinds())

        // A type change on the same package-owned path is also delegated.
        File(rootfs, "etc/pkg.conf").mkdirs()
        verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(DifferenceKind.FILE_TYPE_CHANGED !in verification.kinds())

        // As is a permission change.
        File(rootfs, "etc/pkg.conf").delete()
        writeGuestFile(rootfs, "etc/pkg.conf", "enabled=1\n")
        setMode(File(rootfs, "etc/pkg.conf"), "rw-------")
        verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.VALID, verification.level)
        assertTrue(DifferenceKind.PERMISSION_CHANGED !in verification.kinds())
    }

    @Test
    fun `package-owned removal is corruption when the dpkg database did not change`() {
        val manager = RootfsIntegrityManager(temporary.newFolder("ws"))
        val capture = manager.captureInstalled(
            workspaceId = "ws-1",
            rootfs = rootfs,
            distribution = testDistribution(),
            provenance = testProvenance(),
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)

        assertTrue(File(rootfs, "etc/pkg.conf").delete())
        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertFalse(verification.packageDatabaseChanged)
        assertTrue(verification.paths(DifferenceKind.MISSING_MANAGED_FILE).contains("etc/pkg.conf"))
    }

    @Test
    fun `escaping package symlink is reported even after the dpkg database changed`() {
        val manager = RootfsIntegrityManager(temporary.newFolder("ws"))
        val capture = manager.captureInstalled(
            workspaceId = "ws-1",
            rootfs = rootfs,
            distribution = testDistribution(),
            provenance = testProvenance(),
            policy = OwnershipPolicy.debianDefault()
        )
        assertTrue("capture failed: $capture", capture is RootfsIntegrityManager.CaptureResult.Success)

        writeGuestFile(rootfs, "usr/bin/new", "new-v1\n")
        writeList("new", listOf("/usr/bin/new"))
        writeStatus(installed = listOf("pkg", "other", "new"))

        File(temporary.root, "outside.conf").writeText("outside\n")
        assertTrue(File(rootfs, "etc/pkg.conf").delete())
        java.nio.file.Files.createSymbolicLink(
            File(rootfs, "etc/pkg.conf").toPath(),
            java.nio.file.Paths.get("../../../outside.conf")
        )

        val verification = manager.verifyTestRootfs("ws-1", rootfs)
        assertEquals(VerificationLevel.MODIFIED, verification.level)
        assertTrue(verification.packageDatabaseChanged)
        assertTrue(DifferenceKind.EXTERNAL_SYMLINK in verification.kinds())
        assertFalse(verification.recoveryPermitted)
    }

    @Test
    fun `missing dpkg database makes coverage incomplete`() {
        File(rootfs, "var/lib/dpkg/status").delete()
        val generator = RootfsManifestGenerator(clock = { 1_700_000_000_000L }, createdBy = "test")
        val result = generator.generate(
            RootfsManifestGenerator.Request(
                workspaceId = "ws-1",
                rootfs = rootfs,
                generationId = "gen-fixed",
                distribution = testDistribution(),
                provenance = testProvenance(),
                policy = OwnershipPolicy.debianDefault()
            )
        )
        assertTrue(result is RootfsManifestGenerator.Result.Success)
        val manifest = (result as RootfsManifestGenerator.Result.Success).manifest
        assertFalse(manifest.baseline.coverageComplete)
        assertTrue(manifest.baseline.coverageWarnings.any { it.contains("dpkg") })
    }

    private fun writeStatus(installed: List<String>) {
        val text = buildString {
            installed.forEach { name ->
                append("Package: ").append(name).append('\n')
                append("Status: install ok installed\n")
                append("Version: 1.0\n")
                append('\n')
            }
        }
        writeGuestFile(rootfs, "var/lib/dpkg/status", text)
    }

    private fun writeList(name: String, paths: List<String>) {
        writeGuestFile(rootfs, "var/lib/dpkg/info/$name.list", paths.joinToString("\n", postfix = "\n"))
    }
}
