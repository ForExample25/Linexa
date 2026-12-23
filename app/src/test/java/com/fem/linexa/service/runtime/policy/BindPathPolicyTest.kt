package com.fem.linexa.service.runtime.policy

import com.fem.linexa.domain.workspace.BindMount
import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Workspace Permission Profiles, — [BindPathPolicy].
 *
 * These are pure filesystem tests for the ONE custom-bind validator every
 * PRoot launch path uses. They pin the contract that makes a persisted
 * `config.yaml` bind harmless:
 *
 *  - only the canonical `{externalFilesDir}/shared` subtree is accepted;
 *  - `..`, relative paths, the filesystem root, app-private storage, other
 *    workspaces, denied system roots, special files and credential names are
 *    rejected explicitly;
 *  - a symlink that is lexically inside the allowlist but resolves outside it
 *    is rejected;
 *  - a rejected bind never becomes an accepted [BindMount], and a different
 *    valid bind in the same list survives;
 *  - diagnostics carry a hashed source reference, never the raw host path.
 */
class BindPathPolicyTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var allowedRoot: File
    private lateinit var policy: BindPathPolicy

    @Before
    fun setUp() {
        root = tmp.newFolder("bind-policy")
        allowedRoot = File(root, "external/shared").apply { mkdirs() }
        policy = BindPathPolicy(
            allowedBindRoot = allowedRoot,
            appPrivateRoots = listOf(File(root, "files")),
            workspacesRoot = File(root, "files/workspaces")
        )
    }

    private fun validate(host: String, guest: String = "/mnt/data"): BindValidationResult =
        policy.validate(listOf(BindMount(host = host, guest = guest)))

    private fun canonical(file: File): String = file.toPath().toRealPath().toString()

    private fun assertRejected(result: BindValidationResult, code: LaunchDiagnosticCode) {
        assertTrue("a rejected bind must not be accepted", result.accepted.isEmpty())
        assertEquals("exactly one diagnostic expected", 1, result.diagnostics.size)
        assertEquals(code, result.diagnostics.single().code)
    }

    // ── Accepted sources ────────────────────────────────────────────────

    @Test
    fun aDirectoryInsideTheAllowlistIsAcceptedAndCanonicalized() {
        val source = File(allowedRoot, "project").apply { mkdirs() }

        val result = validate(source.absolutePath)

        assertEquals(
            listOf(BindMount(host = canonical(source), guest = "/mnt/data")),
            result.accepted
        )
        assertTrue(result.diagnostics.isEmpty())
    }

    @Test
    fun aRegularFileInsideTheAllowlistIsAccepted() {
        val source = File(allowedRoot, "notes.txt").apply { writeText("hello") }

        val result = validate(source.absolutePath)

        assertEquals(canonical(source), result.accepted.single().host)
        assertTrue(result.diagnostics.isEmpty())
    }

    @Test
    fun theAllowlistRootItselfIsAccepted() {
        val result = validate(allowedRoot.absolutePath)

        assertEquals(canonical(allowedRoot), result.accepted.single().host)
    }

    // ── Source syntax and existence ─────────────────────────────────────

    @Test
    fun aBlankSourceIsRejected() {
        assertRejected(validate("   "), LaunchDiagnosticCode.BIND_SOURCE_EMPTY)
    }

    @Test
    fun aRelativeSourceIsRejected() {
        assertRejected(validate("shared/project"), LaunchDiagnosticCode.BIND_SOURCE_NOT_ABSOLUTE)
    }

    @Test
    fun nulWhitespaceAndColonSourcesAreRejected() {
        assertRejected(
            validate("$allowedRoot/has\u0000nul"),
            LaunchDiagnosticCode.BIND_SOURCE_INVALID
        )
        assertRejected(
            validate("$allowedRoot/has space"),
            LaunchDiagnosticCode.BIND_SOURCE_INVALID
        )
        assertRejected(
            validate("$allowedRoot/has:colon"),
            LaunchDiagnosticCode.BIND_SOURCE_INVALID
        )
    }

    @Test
    fun aTraversalSegmentIsRejectedBeforeCanonicalization() {
        assertRejected(
            validate("$allowedRoot/../escape"),
            LaunchDiagnosticCode.BIND_SOURCE_TRAVERSAL
        )
    }

    @Test
    fun theFilesystemRootIsRejected() {
        assertRejected(validate("/"), LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT)
    }

    @Test
    fun aMissingSourceIsRejected() {
        assertRejected(
            validate(File(allowedRoot, "missing").absolutePath),
            LaunchDiagnosticCode.BIND_SOURCE_MISSING
        )
    }

    @Test
    fun aSpecialFileIsRejectedEvenInsideTheAllowlist() {
        // /dev/null exists on every supported host and is neither a directory
        // nor a regular file. The special-file check runs before the allowlist
        // check, so this also proves a device can never become a bind source.
        assertRejected(validate("/dev/null"), LaunchDiagnosticCode.BIND_SOURCE_SPECIAL_FILE)
    }

    // ── Allowlist and deny-list ─────────────────────────────────────────

    @Test
    fun aPathOutsideTheAllowlistIsRejected() {
        val outside = tmp.newFolder("outside-allowlist")

        val result = validate(outside.absolutePath)

        assertTrue("no outside path may be accepted", result.accepted.isEmpty())
        assertEquals(1, result.diagnostics.size)
        assertTrue(
            "outside paths must classify as allowlist/denied-root, not as a valid bind",
            result.diagnostics.single().code in setOf(
                LaunchDiagnosticCode.BIND_SOURCE_OUTSIDE_ALLOWED_ROOT,
                LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT
            )
        )
    }

    @Test
    fun aDeniedSystemRootIsRejected() {
        assumeTrue("/proc/self must exist on this host", File("/proc/self").exists())

        assertRejected(
            validate("/proc/self"),
            LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT
        )
    }

    @Test
    fun appPrivateStorageIsRejected() {
        val source = File(root, "files/databases").apply { mkdirs() }

        assertRejected(validate(source.absolutePath), LaunchDiagnosticCode.BIND_SOURCE_APP_PRIVATE)
    }

    @Test
    fun anotherWorkspaceRootfsIsRejected() {
        val source = File(root, "files/workspaces/ws-2/rootfs").apply { mkdirs() }

        assertRejected(validate(source.absolutePath), LaunchDiagnosticCode.BIND_SOURCE_OTHER_WORKSPACE)
    }

    @Test
    fun aCredentialDirectoryInsideTheAllowlistIsRejected() {
        val source = File(allowedRoot, ".ssh").apply { mkdirs() }

        assertRejected(validate(source.absolutePath), LaunchDiagnosticCode.BIND_SOURCE_CREDENTIAL)
    }

    @Test
    fun aCredentialSuffixInsideTheAllowlistIsRejected() {
        val source = File(allowedRoot, "server.pem").apply { writeText("secret") }

        assertRejected(validate(source.absolutePath), LaunchDiagnosticCode.BIND_SOURCE_CREDENTIAL)
    }

    @Test
    fun aSymlinkThatEscapesTheAllowlistIsRejected() {
        val outside = tmp.newFolder("outside-target")
        val link = File(allowedRoot, "escape-link")
        val created = runCatching {
            Files.createSymbolicLink(link.toPath(), outside.toPath())
        }.isSuccess
        assumeTrue("this host cannot create symlinks", created)

        assertRejected(validate(link.absolutePath), LaunchDiagnosticCode.BIND_SOURCE_SYMLINK_ESCAPE)
    }

    @Test
    fun anUnavailableAllowlistFailsClosed() {
        val missingRootPolicy = BindPathPolicy(
            allowedBindRoot = File(root, "external/does-not-exist"),
            appPrivateRoots = listOf(File(root, "files")),
            workspacesRoot = File(root, "files/workspaces")
        )
        val source = File(root, "files/somewhere").apply { mkdirs() }

        val result = missingRootPolicy.validate(
            listOf(BindMount(host = source.absolutePath, guest = "/mnt/data"))
        )

        assertRejected(result, LaunchDiagnosticCode.BIND_SOURCE_ALLOWLIST_UNAVAILABLE)
    }

    // ── Guest destination ───────────────────────────────────────────────

    @Test
    fun aBlankRelativeOrTraversingGuestIsRejected() {
        val source = File(allowedRoot, "project").apply { mkdirs() }.absolutePath

        assertRejected(validate(source, guest = " "), LaunchDiagnosticCode.BIND_GUEST_INVALID)
        assertRejected(validate(source, guest = "mnt/data"), LaunchDiagnosticCode.BIND_GUEST_INVALID)
        assertRejected(validate(source, guest = "/mnt/../etc"), LaunchDiagnosticCode.BIND_GUEST_INVALID)
    }

    @Test
    fun theGuestRootAndLaunchOwnedMountsAreReserved() {
        val source = File(allowedRoot, "project").apply { mkdirs() }.absolutePath

        listOf(
            "/",
            "/proc",
            "/proc/self",
            "/sys",
            "/dev",
            "/dev/shm",
            "/run",
            "/mnt/shared",
            "/mnt/shared/photos"
        ).forEach { guest ->
            assertRejected(validate(source, guest = guest), LaunchDiagnosticCode.BIND_GUEST_RESERVED)
        }
    }

    @Test
    fun anOrdinaryGuestDestinationIsAccepted() {
        val source = File(allowedRoot, "project").apply { mkdirs() }

        val result = validate(source.absolutePath, guest = "/home/linexa/project")

        assertEquals("/home/linexa/project", result.accepted.single().guest)
    }

    // ── List semantics ──────────────────────────────────────────────────

    @Test
    fun oneInvalidBindDoesNotDiscardAValidOne() {
        val valid = File(allowedRoot, "valid").apply { mkdirs() }

        val result = policy.validate(
            listOf(
                BindMount(host = "/proc/self", guest = "/mnt/proc"),
                BindMount(host = valid.absolutePath, guest = "/mnt/valid")
            )
        )

        assertEquals(1, result.accepted.size)
        assertEquals("/mnt/valid", result.accepted.single().guest)
        assertEquals(1, result.diagnostics.size)
        assertEquals(LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT, result.diagnostics.single().code)
        assertEquals(0, result.diagnostics.single().bindIndex)
        assertEquals(
            "a source rejection must name the guest destination, never the host path",
            "/mnt/proc",
            result.diagnostics.single().guestPath
        )
    }

    @Test
    fun aDuplicateGuestKeepsTheFirstValidBind() {
        val first = File(allowedRoot, "first").apply { mkdirs() }
        val second = File(allowedRoot, "second").apply { mkdirs() }

        val result = policy.validate(
            listOf(
                BindMount(host = first.absolutePath, guest = "/mnt/shared-by-user"),
                BindMount(host = second.absolutePath, guest = "/mnt/shared-by-user")
            )
        )

        assertEquals(1, result.accepted.size)
        assertEquals(canonical(first), result.accepted.single().host)
        assertEquals(LaunchDiagnosticCode.BIND_DUPLICATE_GUEST, result.diagnostics.single().code)
        assertEquals(1, result.diagnostics.single().bindIndex)
    }

    @Test
    fun diagnosticsNeverCarryTheRawHostPath() {
        val source = File(allowedRoot, "very-secret-name").absolutePath

        val result = validate(source)
        val diagnostic = result.diagnostics.single()

        assertFalse(
            "the raw host path must not appear in the diagnostic",
            diagnostic.toString().contains(source)
        )
        assertFalse(
            "the source basename must not appear in the diagnostic",
            diagnostic.toString().contains("very-secret-name")
        )
        assertNotNull("a stable non-reversible reference is required", diagnostic.sourceRef)
        assertEquals(12, diagnostic.sourceRef!!.length)
    }
}
