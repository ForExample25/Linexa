package com.fem.linexa.service.installer

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Source-level contract for the four `Ready` promotion paths. The two Android
 * `Service` classes cannot be constructed in a pure JVM test, so this pins the
 * properties the finalizer migration is supposed to guarantee.
 */
class RootFsFinalizerWiringSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = "src/main/java/com/fem/linexa/service/installer/RootFsFinalizer.kt"
        var dir: File? = File(System.getProperty("user.dir"))
        while (dir != null) {
            if (File(dir, marker).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun source(relative: String): String =
        File(moduleRoot, "src/main/java/$relative").readText()

    /** Comments removed so prose cannot satisfy or violate a contract. */
    private fun code(text: String): String = text
        .replace(Regex("/\\*[\\s\\S]*?\\*/"), "")
        .lineSequence()
        .filterNot { it.trimStart().startsWith("//") }
        .joinToString("\n")

    private fun assertCompletedOnlyInsideReady(
        code: String,
        readyMarker: String,
        failedMarker: String,
        completedCall: String
    ) {
        assertTrue("the Ready branch must exist", code.contains(readyMarker))
        assertTrue("the Failed branch must exist", code.contains(failedMarker))
        val readyBranch = code.substringAfter(readyMarker).substringBefore(failedMarker)
        assertTrue("success must be emitted in the Ready branch", readyBranch.contains(completedCall))
    }

    @Test
    fun downloadServiceFinalizesAndNeverWritesReadyDirectly() {
        val code = code(source("com/fem/linexa/service/distro/DownloadService.kt"))

        assertTrue(code.contains("rootFsFinalizer.finalize("))
        assertFalse(
            "the download path must not bypass the finalizer",
            code.contains("updateStatus(workspaceId, WorkspaceStatus.Ready)")
        )
        assertCompletedOnlyInsideReady(
            code = code,
            readyMarker = "is RootFsFinalizationResult.Ready ->",
            failedMarker = "is RootFsFinalizationResult.Failed ->",
            completedCall = "DownloadEvent.Completed"
        )
        val readyBranch = code
            .substringAfter("is RootFsFinalizationResult.Ready ->")
            .substringBefore("is RootFsFinalizationResult.Failed ->")
        assertTrue(readyBranch.contains("OperationRegistry.State.COMPLETED"))
        assertTrue(
            "a verification failure must emit Failed",
            code.contains("DownloadEvent.Failed(workspaceId, outcome.reason)")
        )
        assertTrue(
            "a verification failure must finish the operation FAILED",
            code.substringAfter("is RootFsFinalizationResult.Failed ->")
                .substringBefore("RootFsFinalizationResult.WorkspaceMissing")
                .contains("OperationRegistry.State.FAILED")
        )
    }

    @Test
    fun importServiceSplitsAnalyzeThenFinalizesAndNeverWritesReadyDirectly() {
        val code = code(source("com/fem/linexa/service/importservice/ImportService.kt"))

        assertTrue(
            "the analysis must be retained for the finalizer plan",
            code.contains("installer.analyze(workspaceId, uri, expectedSha256)")
        )
        assertTrue(code.contains("installer.install(workspaceId, analysis)"))
        assertFalse(
            "the one-shot install would discard the analysis the finalizer needs",
            code.contains("installer.install(workspaceId, uri")
        )
        assertTrue(code.contains("rootFsFinalizer.finalize("))
        assertFalse(
            "the import path must not bypass the finalizer",
            code.contains("updateStatus(workspaceId, WorkspaceStatus.Ready)")
        )
        assertCompletedOnlyInsideReady(
            code = code,
            readyMarker = "is RootFsFinalizationResult.Ready ->",
            failedMarker = "is RootFsFinalizationResult.Failed ->",
            completedCall = "ImportEvent.Completed"
        )
        assertTrue(
            "a verification failure must emit Failed",
            code.contains("ImportEvent.Failed(workspaceId, outcome.reason)")
        )
    }

    @Test
    fun confirmedInstallUsesTheFinalizerAndKeepsTheVerifyingPhase() {
        val code = code(source("com/fem/linexa/service/installer/InstallCoordinator.kt"))

        assertTrue(code.contains("rootFsFinalizer.finalize("))
        assertTrue(code.contains("InstallStep.VERIFYING"))
        assertTrue(code.contains("RootFsVerificationPlan.forInstall("))
        assertFalse(code.contains("updateStatus(p.workspaceId, WorkspaceStatus.Ready)"))
        assertFalse(
            "the finalizer owns the runtime; a second nullable runtime seam must not remain",
            code.contains("private val containerRuntime")
        )
    }

    @Test
    fun recoveryUsesTheFinalizerAndNeverPromotesStructurally() {
        val code = code(source("com/fem/linexa/service/installer/InstallRecoveryManager.kt"))

        assertTrue(code.contains("rootFsFinalizer.finalize(plan)"))
        assertTrue(code.contains("RootFsVerificationPlan.forRecovery("))
        assertTrue(
            "recovery must atomically own the RootFS slot, not observe it once",
            code.contains("claimMaintenance(")
        )
        assertTrue(
            "every recovery pass must release the slot it acquired",
            code.contains("releaseMaintenance(")
        )
        assertFalse(
            "a one-shot activeForSlot guard is check-then-act and must not be the only protection",
            code.contains("if (operationRegistry?.activeForSlot(")
        )
        assertFalse(code.contains("updateStatus(workspaceId, WorkspaceStatus.Ready)"))
    }
}
