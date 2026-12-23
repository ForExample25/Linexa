package com.fem.linexa.service.installer

import android.app.Application
import com.fem.linexa.domain.runtime.CommandResult
import com.fem.linexa.domain.workspace.DistroInfo
import com.fem.linexa.domain.workspace.RuntimeConfig
import com.fem.linexa.domain.workspace.TerminalSettings
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.WorkspaceRepository
import com.fem.linexa.domain.workspace.WorkspaceStatus
import com.fem.linexa.service.rootfs.DeclaredHealthCheck
import com.fem.linexa.service.rootfs.RootFsDescriptor
import com.fem.linexa.service.rootfs.RootFsMetadata
import com.fem.linexa.service.runtime.WorkspaceFileManager
import com.fem.linexa.service.runtime.container.ContainerRuntime
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.mockito.Mockito

/**
 * R2 contract for the single `Ready` gate. The fake repository makes the
 * atomic mutation observable; the verifier and runtime are mocked at their
 * suspend entry points with the default-answer technique (Mockito matchers and
 * suspend continuations do not mix).
 */
class RootFsFinalizerTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var app: Application
    private lateinit var fileManager: WorkspaceFileManager
    private lateinit var repository: RecordingFinalizerRepository
    private lateinit var verifier: RootfsRuntimeVerifier
    private lateinit var runtime: ContainerRuntime
    private lateinit var finalizer: DefaultRootFsFinalizer

    private val execCommands = mutableListOf<String>()
    private var execResult: () -> CommandResult = { CommandResult(0, "ok") }
    private var proofResult: () -> String? = { null }

    @Before
    fun setUp() {
        val filesDir = tmp.newFolder("files")
        app = Mockito.mock(Application::class.java)
        Mockito.`when`(app.filesDir).thenReturn(filesDir)
        Mockito.`when`(app.cacheDir).thenReturn(tmp.newFolder("cache"))

        fileManager = WorkspaceFileManager(app)
        repository = RecordingFinalizerRepository()
        verifier = Mockito.mock(RootfsRuntimeVerifier::class.java) { invocation ->
            if (invocation.method.name == "verifyInstalled") {
                proofResult()
            } else {
                Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        runtime = Mockito.mock(ContainerRuntime::class.java) { invocation ->
            if (invocation.method.name == "exec") {
                execCommands += invocation.getArgument<String>(2)
                execResult()
            } else {
                Mockito.RETURNS_DEFAULTS.answer(invocation)
            }
        }
        finalizer = DefaultRootFsFinalizer(repository, fileManager, verifier, runtime, app)
    }

    private fun metadata(
        id: String,
        status: WorkspaceStatus = WorkspaceStatus.Importing(0f)
    ): WorkspaceMetadata = WorkspaceMetadata(
        id = id,
        status = status,
        distro = DistroInfo("Debian", "13", "arm64-v8a"),
        displayName = id,
        avatarLetter = "D",
        avatarColorHex = "#000000",
        rootfsPath = fileManager.getRootfsPath(id).absolutePath,
        createdAt = 1_700_000_000_000L,
        runtimeConfig = RuntimeConfig(),
        terminalSettings = TerminalSettings(),
        featureToggles = emptyMap()
    )

    private fun plan(
        id: String,
        declaration: RootFsDeclaration = RootFsDeclaration.None,
        evidence: RootFsVerificationEvidence = RootFsVerificationEvidence.InstallerSmokePassed,
        requiredDirectories: List<String> = listOf("etc", "usr"),
        shellCandidates: List<String> = listOf("bin/sh")
    ): RootFsVerificationPlan = RootFsVerificationPlan(
        workspaceId = id,
        requiredDirectories = requiredDirectories,
        shellCandidates = shellCandidates,
        declaration = declaration,
        evidence = evidence,
        context = "distro=Debian version=13 arch=arm64-v8a profile=generic"
    )

    private fun createRootfs(
        id: String,
        dirs: List<String> = listOf("etc", "usr", "bin"),
        shell: Boolean = true,
        anyFile: Boolean = true
    ): File {
        val rootfs = fileManager.getRootfsPath(id)
        dirs.forEach { assertTrue(File(rootfs, it).mkdirs()) }
        if (shell) {
            File(rootfs, "bin/sh").apply {
                writeText("#!/bin/sh\nexit 0\n")
                setExecutable(true)
            }
        }
        if (anyFile && !shell) {
            File(rootfs, "etc/os-release").writeText("ID=debian\n")
        }
        return rootfs
    }

    private fun seed(id: String, status: WorkspaceStatus = WorkspaceStatus.Importing(0f)) {
        repository.seed(metadata(id, status))
    }

    @Test
    fun validTreeWithoutADeclaredCheckBecomesReadyInOneMutation() {
        val id = "valid-ws"
        seed(id)
        createRootfs(id)
        val transformCalls = mutableListOf<String>()

        val result = runBlocking {
            finalizer.finalize(plan(id)) { row ->
                transformCalls += row.id
                row.copy(
                    attributes = row.attributes + ("sha256" to "deadbeef"),
                    featureToggles = mapOf("ssh" to true)
                )
            }
        }

        assertEquals(RootFsFinalizationResult.Ready(id), result)
        assertEquals(listOf(id), transformCalls)
        assertEquals(1, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
        val persisted = repository.getByIdSync(id)!!
        assertEquals(WorkspaceStatus.Ready, persisted.status)
        assertEquals("deadbeef", persisted.attributes["sha256"])
        assertEquals(mapOf("ssh" to true), persisted.featureToggles)
        assertTrue("a declared-check-free install runs no guest command", execCommands.isEmpty())
    }

    @Test
    fun declaredCheckThatExitsZeroBecomesReady() {
        val id = "check-ok-ws"
        seed(id)
        createRootfs(id)

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("test -x /bin/sh"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertEquals(RootFsFinalizationResult.Ready(id), result)
        assertEquals(listOf("test -x /bin/sh"), execCommands)
        assertEquals(WorkspaceStatus.Ready, repository.getByIdSync(id)?.status)
    }

    @Test
    fun declaredCheckFailureBecomesBrokenWithCommandExitAndTail() {
        val id = "check-fail-ws"
        seed(id)
        createRootfs(id)
        execResult = { CommandResult(7, "first line\nmissing /usr/bin/apt-get") }

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("test -x /usr/bin/apt-get"),
                        RootFsDeclarationSource.WORKSPACE_CONFIG
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        val reason = (result as RootFsFinalizationResult.Failed).reason
        assertTrue("reason must name the command: $reason", reason.contains("test -x /usr/bin/apt-get"))
        assertTrue("reason must carry the exit code: $reason", reason.contains("exit 7"))
        assertTrue("reason must carry the output tail: $reason", reason.contains("missing /usr/bin/apt-get"))
        val status = repository.getByIdSync(id)?.status
        assertTrue("failure must persist Broken", status is WorkspaceStatus.Broken)
        assertFalse("failure must never persist Ready", status is WorkspaceStatus.Ready)
    }

    @Test
    fun declaredCheckThatThrowsBecomesBrokenWithoutCrashing() {
        val id = "check-throw-ws"
        seed(id)
        createRootfs(id)
        execResult = { throw IllegalStateException("runtime died") }

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("true"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("could not run"))
        assertTrue(repository.getByIdSync(id)?.status is WorkspaceStatus.Broken)
    }

    @Test
    fun declaredCheckWithNoRuntimeFailsClosedWithTheApprovedCopy() {
        val id = "no-runtime-ws"
        seed(id)
        createRootfs(id)
        val noRuntimeFinalizer = DefaultRootFsFinalizer(repository, fileManager, verifier, null, app)

        val result = runBlocking {
            noRuntimeFinalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("true"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertEquals(
            DefaultRootFsFinalizer.ENGLISH_RUNTIME_UNAVAILABLE,
            (result as RootFsFinalizationResult.Failed).reason
        )
        assertTrue("no runtime call can happen", execCommands.isEmpty())
        assertFalse(repository.getByIdSync(id)?.status is WorkspaceStatus.Ready)
    }

    @Test
    fun missingRequiredDirectoryFailsBeforeAnyGuestCommand() {
        val id = "missing-dir-ws"
        seed(id)
        createRootfs(id, dirs = listOf("etc", "bin"))

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("true"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("missing essential dirs: usr"))
        assertTrue(execCommands.isEmpty())
        assertTrue(repository.getByIdSync(id)?.status is WorkspaceStatus.Broken)
    }

    @Test
    fun missingShellFailsBeforeAnyGuestCommand() {
        val id = "missing-shell-ws"
        seed(id)
        createRootfs(id, shell = false)

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("true"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("no declared shell"))
        assertTrue(execCommands.isEmpty())
    }

    @Test
    fun emptyRootfsFails() {
        val id = "empty-ws"
        seed(id)
        createRootfs(id, shell = false, anyFile = false)

        val result = runBlocking {
            finalizer.finalize(plan(id, shellCandidates = emptyList()))
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("empty"))
    }

    @Test
    fun missingRowReturnsWorkspaceMissingWithoutTouchingDisk() {
        val result = runBlocking { finalizer.finalize(plan("no-row-ws")) }

        assertEquals(RootFsFinalizationResult.WorkspaceMissing, result)
        assertEquals(0, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun brokenRowIsAStatusConflictAndIsNeverOverwritten() {
        val id = "broken-ws"
        seed(id, WorkspaceStatus.Broken("old failure"))
        createRootfs(id)

        val result = runBlocking { finalizer.finalize(plan(id)) }

        assertEquals(
            RootFsFinalizationResult.StatusConflict(WorkspaceStatus.Broken("old failure")),
            result
        )
        assertEquals(WorkspaceStatus.Broken("old failure"), repository.getByIdSync(id)?.status)
        assertEquals(0, repository.mutateCalls)
    }

    @Test
    fun alreadyReadyRowIsIdempotentWithoutASecondWriteOrCheck() {
        val id = "already-ready-ws"
        seed(id, WorkspaceStatus.Ready)
        createRootfs(id)

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("must-not-run"),
                        RootFsDeclarationSource.INSTALL_ANALYSIS
                    )
                )
            )
        }

        assertEquals(RootFsFinalizationResult.Ready(id), result)
        assertEquals(0, repository.mutateCalls)
        assertTrue(execCommands.isEmpty())
        assertEquals(WorkspaceStatus.Ready, repository.getByIdSync(id)?.status)
    }

    @Test
    fun aThrowingMetadataTransformPropagatesAndWritesNothing() {
        val id = "transform-throw-ws"
        seed(id)
        createRootfs(id)

        try {
            runBlocking {
                finalizer.finalize(plan(id)) { throw IllegalStateException("caller bug") }
            }
            fail("the caller's transform exception must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("caller bug", e.message)
        }

        assertEquals(WorkspaceStatus.Importing(0f), repository.getByIdSync(id)?.status)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun cancellationDuringTheHealthCheckIsRethrownAndWritesNoTerminalStatus() {
        val id = "cancelled-ws"
        seed(id)
        createRootfs(id)
        execResult = { throw CancellationException("cancelled by user") }

        try {
            runBlocking {
                finalizer.finalize(
                    plan(
                        id,
                        declaration = RootFsDeclaration.Declared(
                            DeclaredHealthCheck("sleep 60"),
                            RootFsDeclarationSource.INSTALL_ANALYSIS
                        )
                    )
                )
            }
            fail("cancellation must be rethrown")
        } catch (e: CancellationException) {
            assertEquals("cancelled by user", e.message)
        }

        assertEquals(WorkspaceStatus.Importing(0f), repository.getByIdSync(id)?.status)
    }

    @Test
    fun recoveryBootProofFailureBecomesBrokenAndSkipsTheDeclaredCheck() {
        val id = "proof-fail-ws"
        seed(id)
        createRootfs(id)
        proofResult = { "rootfs did not boot" }

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("must-not-run"),
                        RootFsDeclarationSource.WORKSPACE_CONFIG
                    ),
                    evidence = RootFsVerificationEvidence.None
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        val reason = (result as RootFsFinalizationResult.Failed).reason
        assertTrue("reason must name the failed proof: $reason", reason.contains("runtime proof failed"))
        assertTrue(execCommands.isEmpty())
        assertTrue(repository.getByIdSync(id)?.status is WorkspaceStatus.Broken)
    }

    @Test
    fun recoveryBootProofThenDeclaredCheckCanBecomeReady() {
        val id = "proof-ok-ws"
        seed(id)
        createRootfs(id)

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Declared(
                        DeclaredHealthCheck("test -x /bin/sh"),
                        RootFsDeclarationSource.WORKSPACE_CONFIG
                    ),
                    evidence = RootFsVerificationEvidence.None
                )
            )
        }

        assertEquals(RootFsFinalizationResult.Ready(id), result)
        assertEquals(listOf("test -x /bin/sh"), execCommands)
    }

    @Test
    fun recoveryWithNoRuntimeAndNoDeclaredCheckUsesTheProofReason() {
        val id = "proof-no-runtime-ws"
        seed(id)
        createRootfs(id)
        proofResult = { "the runtime verifier threw: no proot" }
        val noRuntimeFinalizer = DefaultRootFsFinalizer(repository, fileManager, verifier, null, app)

        val result = runBlocking {
            noRuntimeFinalizer.finalize(
                plan(id, evidence = RootFsVerificationEvidence.None)
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("no proot"))
        assertFalse(
            (result as RootFsFinalizationResult.Failed).reason
                .contains("container runtime is unavailable")
        )
    }

    @Test
    fun invalidDeclarationFailsClosedWithoutRunningACheck() {
        val id = "invalid-declaration-ws"
        seed(id)
        createRootfs(id)

        val result = runBlocking {
            finalizer.finalize(
                plan(
                    id,
                    declaration = RootFsDeclaration.Invalid(
                        RootFsDeclarationSource.WORKSPACE_CONFIG,
                        "linexa: expected a mapping"
                    )
                )
            )
        }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertTrue((result as RootFsFinalizationResult.Failed).reason.contains("could not be read"))
        assertTrue(execCommands.isEmpty())
    }

    @Test
    fun installPlanCarriesTheDescriptorDeclarationAndSmokeEvidence() {
        val declared = RootFsMetadata(
            schemaVersion = 1,
            distro = com.fem.linexa.service.rootfs.DeclaredDistro("debian", "Debian", "13"),
            architecture = com.fem.linexa.service.rootfs.DeclaredArchitecture.ARM64,
            healthCheck = DeclaredHealthCheck("test -x /bin/sh")
        )
        val analysis = AnalyzeResult.Success(
            sha256 = "abc",
            requiredStorageBytes = 1,
            archiveBytes = 1,
            totalEntries = 1,
            identity = RootFsProbe.Identity(
                distroId = RootFsProbe.DistroId.DEBIAN,
                distroName = "Debian",
                version = "13",
                arch = RootFsProbe.RootFsArch.ARM64_V8A,
                detected = true
            ),
            requiredFreeBytes = 1,
            capturedConfig = null,
            descriptor = RootFsDescriptor(
                metadata = declared,
                archiveFormat = null
            ),
            profileId = "debian"
        )

        val plan = RootFsVerificationPlan.forInstall("plan-ws", analysis)

        assertEquals(RootFsVerificationEvidence.InstallerSmokePassed, plan.evidence)
        val declaration = plan.declaration as RootFsDeclaration.Declared
        assertEquals("test -x /bin/sh", declaration.healthCheck?.command)
        assertEquals(RootFsDeclarationSource.INSTALL_ANALYSIS, declaration.source)
    }

    @Test
    fun undeclaredAnalysisMapsToNoneNotInvalid() {
        val analysis = AnalyzeResult.Success(
            sha256 = "abc",
            requiredStorageBytes = 1,
            archiveBytes = 1,
            totalEntries = 1,
            identity = RootFsProbe.Identity(
                distroId = RootFsProbe.DistroId.DEBIAN,
                distroName = "Debian",
                version = "13",
                arch = RootFsProbe.RootFsArch.ARM64_V8A,
                detected = true
            ),
            requiredFreeBytes = 1,
            capturedConfig = null,
            descriptor = RootFsDescriptor.UNDECLARED,
            profileId = "debian"
        )

        assertEquals(
            RootFsDeclaration.None,
            RootFsVerificationPlan.forInstall("undeclared-ws", analysis).declaration
        )
    }

    // ---------------------------------------------------------------------
    // F4/F5/F7/F11 (R2 hardening): the pre-read is not authoritative. Each
    // test interleaves a second writer at the exact mutate boundary and
    // asserts the final row, not just the returned value.
    // ---------------------------------------------------------------------

    @Test
    fun rowDeletedBetweenThePreReadAndTheReadyWriteIsWorkspaceMissing() {
        val id = "deleted-at-boundary-ws"
        seed(id)
        createRootfs(id)
        repository.beforeMutate = { ws ->
            repository.removeForTest(ws)
        }

        val result = runBlocking { finalizer.finalize(plan(id)) }

        assertEquals(RootFsFinalizationResult.WorkspaceMissing, result)
        assertEquals(1, repository.mutateCalls)
        assertNull("no row may be recreated by the failed write", repository.getByIdSync(id))
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun busyStatusWrittenAtTheBoundaryIsAConflictAndIsPreserved() {
        val id = "deleting-at-boundary-ws"
        seed(id)
        createRootfs(id)
        repository.beforeMutate = { ws ->
            repository.forceStatusForTest(ws, WorkspaceStatus.Deleting)
        }

        val result = runBlocking {
            finalizer.finalize(plan(id)) { row ->
                row.copy(attributes = row.attributes + ("sha256" to "must-not-be-applied"))
            }
        }

        assertEquals(RootFsFinalizationResult.StatusConflict(WorkspaceStatus.Deleting), result)
        assertEquals(WorkspaceStatus.Deleting, repository.getByIdSync(id)?.status)
        assertNull(
            "the caller transform must not decorate a row the finalizer rejected",
            repository.getByIdSync(id)?.attributes?.get("sha256")
        )
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun readyWrittenAtTheBoundaryIsIdempotentAndKeepsTheConcurrentRow() {
        val id = "ready-at-boundary-ws"
        seed(id)
        createRootfs(id)
        repository.beforeMutate = { ws ->
            repository.forceStatusForTest(ws, WorkspaceStatus.Ready)
        }

        val result = runBlocking {
            finalizer.finalize(plan(id)) { row ->
                row.copy(attributes = row.attributes + ("sha256" to "must-not-be-applied"))
            }
        }

        assertEquals(RootFsFinalizationResult.Ready(id), result)
        val persisted = repository.getByIdSync(id)!!
        assertEquals(WorkspaceStatus.Ready, persisted.status)
        assertNull(persisted.attributes["sha256"])
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun verificationFailureDoesNotOverwriteAConcurrentReadyRow() {
        val id = "ready-during-failure-ws"
        seed(id)
        // Missing "usr" makes verification fail and route into persistBroken.
        createRootfs(id, dirs = listOf("etc", "bin"))
        repository.beforeMutate = { ws ->
            repository.forceStatusForTest(ws, WorkspaceStatus.Ready)
        }

        val result = runBlocking { finalizer.finalize(plan(id)) }

        assertTrue(result is RootFsFinalizationResult.Failed)
        assertEquals(
            "a verified Ready row must win over the failed attempt",
            WorkspaceStatus.Ready,
            repository.getByIdSync(id)?.status
        )
        assertEquals(1, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun readyWritePersistenceFailureRecordsBrokenWithTheApprovedCopy() {
        val id = "persist-fail-ws"
        seed(id)
        createRootfs(id)
        repository.mutateFailuresRemaining = 1

        val result = runBlocking { finalizer.finalize(plan(id)) }

        assertEquals(
            RootFsFinalizationResult.Failed("Workspace record could not be persisted"),
            result
        )
        assertEquals(
            WorkspaceStatus.Broken("Workspace record could not be persisted"),
            repository.getByIdSync(id)?.status
        )
        assertEquals("the Ready write and the Broken write both ran", 2, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun doublePersistenceFailureLeavesTheRowUnchangedWithoutThrowing() {
        val id = "persist-double-fail-ws"
        seed(id)
        createRootfs(id)
        repository.mutateFailuresRemaining = 2

        val result = runBlocking { finalizer.finalize(plan(id)) }

        assertEquals(
            RootFsFinalizationResult.Failed("Workspace record could not be persisted"),
            result
        )
        assertEquals(
            "the fallback Broken write also failed, so the original row must stand",
            WorkspaceStatus.Importing(0f),
            repository.getByIdSync(id)?.status
        )
        assertEquals(2, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun cancellationAtTheReadyWriteIsRethrownWithoutABrokenWrite() {
        val id = "cancel-at-boundary-ws"
        seed(id)
        createRootfs(id)
        repository.cancelNextMutate = true

        try {
            runBlocking { finalizer.finalize(plan(id)) }
            fail("cancellation at the persistence boundary must be rethrown")
        } catch (e: CancellationException) {
            assertEquals("cancelled at the persistence boundary", e.message)
        }

        assertEquals(WorkspaceStatus.Importing(0f), repository.getByIdSync(id)?.status)
        assertEquals("only the cancelled write ran", 1, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
    }

    @Test
    fun cancellationDuringTheRecoveryBootProofWritesNoTerminalStatus() {
        val id = "cancel-proof-ws"
        seed(id)
        createRootfs(id)
        proofResult = { throw CancellationException("proof cancelled by user") }

        try {
            runBlocking {
                finalizer.finalize(plan(id, evidence = RootFsVerificationEvidence.None))
            }
            fail("boot-proof cancellation must be rethrown")
        } catch (e: CancellationException) {
            assertEquals("proof cancelled by user", e.message)
        }

        assertEquals(WorkspaceStatus.Importing(0f), repository.getByIdSync(id)?.status)
        assertEquals(0, repository.mutateCalls)
        assertEquals(0, repository.updateStatusCalls.size)
        assertTrue(execCommands.isEmpty())
    }
}

/** Records the atomic mutation count and never fails unless a test asks it to. */
private class RecordingFinalizerRepository : WorkspaceRepository {
    private val store = mutableMapOf<String, WorkspaceMetadata>()
    private val all = MutableStateFlow<List<WorkspaceMetadata>>(emptyList())
    var mutateCalls: Int = 0
        private set
    /** Mutations that should throw before applying, to test persistence failure. */
    var mutateFailuresRemaining: Int = 0
    /** First mutation throws CancellationException (no row write). */
    var cancelNextMutate: Boolean = false
    /** Runs before each mutation reads the row; lets a test interleave a writer. */
    var beforeMutate: ((String) -> Unit)? = null
    val updateStatusCalls = mutableListOf<Pair<String, WorkspaceStatus>>()

    fun seed(metadata: WorkspaceMetadata) {
        store[metadata.id] = metadata
        all.value = store.values.toList()
    }

    /** Test-only interleaving: change the row between the pre-read and mutate. */
    fun forceStatusForTest(id: String, status: WorkspaceStatus) {
        store[id]?.let { store[id] = it.copy(status = status) }
        all.value = store.values.toList()
    }

    /** Test-only interleaving: the row disappears before the mutate reads it. */
    fun removeForTest(id: String) {
        store.remove(id)
        all.value = store.values.toList()
    }

    override fun observeAll(): Flow<List<WorkspaceMetadata>> = all

    override fun observeById(id: String): Flow<WorkspaceMetadata?> = MutableStateFlow(store[id])

    override suspend fun getById(id: String): WorkspaceMetadata? = store[id]

    /** Non-suspending read for assertions. */
    fun getByIdSync(id: String): WorkspaceMetadata? = store[id]

    override suspend fun insert(metadata: WorkspaceMetadata) {
        store[metadata.id] = metadata
        all.value = store.values.toList()
    }

    override suspend fun update(metadata: WorkspaceMetadata) {
        store[metadata.id] = metadata
        all.value = store.values.toList()
    }

    override suspend fun deleteById(id: String) {
        store.remove(id)
        all.value = store.values.toList()
    }

    override suspend fun updateStatus(id: String, status: WorkspaceStatus) {
        updateStatusCalls += id to status
        val current = store[id] ?: return
        store[id] = current.copy(status = status)
        all.value = store.values.toList()
    }

    override suspend fun mutate(
        id: String,
        transform: (WorkspaceMetadata) -> WorkspaceMetadata
    ): WorkspaceMetadata? {
        mutateCalls++
        if (cancelNextMutate) {
            cancelNextMutate = false
            throw CancellationException("cancelled at the persistence boundary")
        }
        if (mutateFailuresRemaining > 0) {
            mutateFailuresRemaining--
            throw java.io.IOException("simulated row-write failure")
        }
        beforeMutate?.invoke(id)
        val current = store[id] ?: return null
        val next = transform(current)
        store[id] = next
        all.value = store.values.toList()
        return next
    }

    override suspend fun updateFeatureToggles(id: String, toggles: Map<String, Boolean>) {
        val current = store[id] ?: return
        store[id] = current.copy(featureToggles = toggles)
        all.value = store.values.toList()
    }

    override suspend fun updateAttributes(id: String, attributes: Map<String, String>) {
        val current = store[id] ?: return
        store[id] = current.copy(attributes = current.attributes + attributes)
        all.value = store.values.toList()
    }
}
