package com.fem.linexa.ui.misc

import com.fem.linexa.ui.misc.WorkspaceMutationPolicy.Decision
import com.fem.linexa.ui.misc.WorkspaceMutationPolicy.Mutation
import com.fem.linexa.ui.misc.WorkspaceMutationPolicy.Scope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  (reworked 2026-12) — the SAF mutation policy, tested without the
 * Android framework.
 *
 * The provider is a thin shell over [WorkspaceMutationPolicy]; these tests pin
 * the destructive rules so `createDocument`, `deleteDocument`,
 * `renameDocument` and writable `openDocument` cannot drift apart.
 *
 * The important change from the original suite: a *running* workspace now
 * accepts writes to user data (`/home`, `/root`, `/tmp`) while still refusing
 * system paths, the rootfs root and PRoot bind mounts. These tests are the
 * contract for that split.
 */
class WorkspaceMutationPolicyTest {

    private val alwaysActive = WorkspaceMutationPolicy.WorkspaceLiveness { true }
    private val neverActive = WorkspaceMutationPolicy.WorkspaceLiveness { false }
    private val noBinds = WorkspaceMutationPolicy.BindMountQuery { _, _ -> false }

    private fun check(
        id: String,
        mutation: Mutation,
        liveness: WorkspaceMutationPolicy.WorkspaceLiveness = neverActive,
        binds: WorkspaceMutationPolicy.BindMountQuery = noBinds
    ) = WorkspaceMutationPolicy.check(id, mutation, liveness, binds)

    private fun assertRefused(decision: Decision, message: String = "") {
        assertTrue("expected Refused, got $decision ($message)", decision is Decision.Refused)
    }

    private fun fileId(vararg segments: String): String =
        LinexaDocumentsMapping.workspaceDocumentId("ws-1") + "/" + segments.joinToString("/")

    // ── inactive workspaces ────────────────────────────────────────────────

    @Test
    fun inactiveWorkspaceAllowsEveryOrdinaryMutation() {
        val id = fileId("usr", "bin", "bash")
        Mutation.entries.forEach { mutation ->
            assertEquals(Decision.Allowed(Scope.SYSTEM), check(id, mutation, neverActive))
        }
    }

    @Test
    fun theRootfsRootItselfIsNeverDeletedOrRenamed() {
        val id = LinexaDocumentsMapping.workspaceDocumentId("ws-1")
        listOf(alwaysActive, neverActive).forEach { liveness ->
            listOf(Mutation.DELETE, Mutation.RENAME, Mutation.WRITE).forEach { mutation ->
                val decision = check(id, mutation, liveness)
                assertRefused(decision, "rootfs root / $mutation")
                assertTrue(
                    (decision as Decision.Refused).reason.contains("Linexa app", ignoreCase = true)
                )
            }
        }
    }

    @Test
    fun theRootfsRootAcceptsCreatesOnlyWhileStopped() {
        val id = LinexaDocumentsMapping.workspaceDocumentId("ws-1")
        assertEquals(Decision.Allowed(Scope.SYSTEM), check(id, Mutation.CREATE, neverActive))
        assertRefused(check(id, Mutation.CREATE, alwaysActive))
    }

    @Test
    fun theVirtualWorkspaceListIsReadOnly() {
        Mutation.entries.forEach { mutation ->
            assertRefused(
                check(LinexaDocumentsMapping.ROOT_CONTAINERS, mutation, neverActive),
                mutation.name
            )
        }
    }

    // ── active workspaces: the user-data carve-out ─────────────────────────

    @Test
    fun activeWorkspaceAcceptsUserDataWrites() {
        val paths = listOf(
            listOf("home", "linexa", "Documents", "report.pdf"),
            listOf("home", "linexa", "Pictures", "photo.jpg"),
            listOf("root", ".config", "app.conf"),
            listOf("tmp", "build.log"),
            listOf("var", "tmp", "session.sock")
        )
        for (segments in paths) {
            val id = fileId(*segments.toTypedArray())
            Mutation.entries.forEach { mutation ->
                assertEquals(
                    "expected ${segments.joinToString("/")} / $mutation to be allowed",
                    Decision.Allowed(Scope.USER_DATA),
                    check(id, mutation, alwaysActive)
                )
            }
        }
    }

    @Test
    fun activeWorkspaceRefusesSystemPathMutations() {
        val paths = listOf(
            listOf("usr", "bin", "bash"),
            listOf("etc", "passwd"),
            listOf("var", "lib", "dpkg", "status"),
            listOf("opt", "tool", "binary"),
            listOf("bin", "sh"),
            listOf("lib", "libc.so")
        )
        for (segments in paths) {
            val id = fileId(*segments.toTypedArray())
            Mutation.entries.forEach { mutation ->
                val decision = check(id, mutation, alwaysActive)
                assertRefused(decision, "${segments.joinToString("/")} / $mutation")
                assertTrue(
                    (decision as Decision.Refused).reason.contains("running", ignoreCase = true)
                )
            }
        }
    }

    @Test
    fun structuralUserDataRootsCannotBeRenamedOrDeletedEvenWhileActive() {
        val roots = listOf(
            listOf("home"),
            listOf("home", "linexa"),
            listOf("root"),
            listOf("tmp")
        )
        for (segments in roots) {
            val id = fileId(*segments.toTypedArray())
            assertRefused(check(id, Mutation.DELETE, alwaysActive), segments.toString())
            assertRefused(check(id, Mutation.RENAME, alwaysActive), segments.toString())
            // Content mutations inside them are still allowed.
            assertEquals(
                Decision.Allowed(Scope.USER_DATA),
                check(id, Mutation.CREATE, alwaysActive)
            )
        }
    }

    @Test
    fun sharedStorageIsUserData() {
        val id = fileId("mnt", "shared", "project.zip")
        Mutation.entries.forEach { mutation ->
            assertEquals(Decision.Allowed(Scope.USER_DATA), check(id, mutation, alwaysActive))
        }
    }

    // ── PRoot bind mounts ─────────────────────────────────────────────────

    @Test
    fun bindMountedPrefixesAreAlwaysRefused() {
        val bindQuery = WorkspaceMutationPolicy.BindMountQuery { _, segments ->
            val guest = "/" + segments.joinToString("/")
            guest == "/proc" || guest.startsWith("/proc/")
        }
        val id = fileId("proc", "self", "status")
        Mutation.entries.forEach { mutation ->
            val decision = check(id, mutation, neverActive, bindQuery)
            assertRefused(decision, mutation.name)
            assertTrue((decision as Decision.Refused).reason.contains("provided"))
        }
        // A sibling path is unaffected.
        assertEquals(
            Decision.Allowed(Scope.USER_DATA),
            check(fileId("home", "linexa", "a.txt"), Mutation.WRITE, neverActive, bindQuery)
        )
    }

    // ── Public root ────────────────────────────────────────────────────────

    @Test
    fun thePublicRootAcceptsCreatesButCannotBeRenamedOrDeleted() {
        assertEquals(Decision.Allowed(Scope.USER_DATA), check(LinexaDocumentsMapping.ROOT_PUBLIC, Mutation.CREATE))
        assertRefused(check(LinexaDocumentsMapping.ROOT_PUBLIC, Mutation.DELETE))
        assertRefused(check(LinexaDocumentsMapping.ROOT_PUBLIC, Mutation.RENAME))
        assertRefused(check(LinexaDocumentsMapping.ROOT_PUBLIC, Mutation.WRITE))
    }

    @Test
    fun publicFilesAreWritableEvenWhenAWorkspaceIsRunning() {
        val id = LinexaDocumentsMapping.childDocumentId(LinexaDocumentsMapping.ROOT_PUBLIC, "notes.txt")
        Mutation.entries.forEach { mutation ->
            assertEquals(Decision.Allowed(Scope.USER_DATA), check(id, mutation, alwaysActive))
        }
    }

    // ── invalid ids ────────────────────────────────────────────────────────

    @Test
    fun unknownDocumentIdsAreRefused() {
        listOf(
            "containers:../escape",
            "containers:ws//double",
            "public/../escape",
            "bogus:root",
            ""
        ).forEach { id ->
            Mutation.entries.forEach { mutation ->
                assertRefused(check(id, mutation, neverActive), "$id / ${mutation.name}")
            }
        }
    }

    @Test
    fun scopeClassificationMatchesTheIntegrityClassifier() {
        assertEquals(Scope.USER_DATA, WorkspaceMutationPolicy.scopeOf(listOf("home", "u")))
        assertEquals(Scope.USER_DATA, WorkspaceMutationPolicy.scopeOf(listOf("root", "x")))
        assertEquals(Scope.USER_DATA, WorkspaceMutationPolicy.scopeOf(listOf("tmp")))
        assertEquals(Scope.USER_DATA, WorkspaceMutationPolicy.scopeOf(listOf("var", "tmp", "x")))
        assertEquals(Scope.SYSTEM, WorkspaceMutationPolicy.scopeOf(listOf("var", "log", "x")))
        assertEquals(Scope.SYSTEM, WorkspaceMutationPolicy.scopeOf(listOf("usr", "bin")))
        assertEquals(Scope.SYSTEM, WorkspaceMutationPolicy.scopeOf(emptyList()))
    }
}
