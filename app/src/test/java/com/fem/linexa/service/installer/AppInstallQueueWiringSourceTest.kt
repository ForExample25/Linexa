package com.fem.linexa.service.installer

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * source pins for the Apps → package-queue wiring.
 *
 * The task exists because a KDoc claimed Apps installs pass through the
 * package queue without an audit tracing the claim. These pins follow the
 * exact call chain, so a refactor cannot silently detach it:
 *
 * `AppInstallCoordinator.runPackageCommand`
 *   → `RuntimeBinder.execCommandStreaming`
 *   → `PRootContainerRuntime.execStreaming` → `execInternal`
 *   → `PackageOperationClassifier.isPackageOperation`
 *   → `PackageOperationCoordinator.runExclusiveControlled(scopeKey = canonical rootfs)`.
 *
 * The Package Manager reaches the same `execInternal` through the same
 * `execCommandStreaming`, carrying its operation id in
 * `PackageOperationContext`; both surfaces therefore share one queue.
 */
class AppInstallQueueWiringSourceTest {

    private lateinit var root: File

    @Before
    fun locate() {
        val marker = "src/main/java/com/fem/linexa/service/installer/AppInstallCoordinator.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker).exists()) {
                root = dir
                return
            }
            dir = dir.parentFile
        }
        root = File(".")
    }

    private fun src(path: String) = File(root, "src/main/java/com/fem/linexa/$path").readText()

    @Test
    fun `apps installs and removals use the one streaming runner`() {
        val coordinator = src("service/installer/AppInstallCoordinator.kt")

        assertEquals(
            "install and remove must both call runPackageCommand",
            2,
            Regex("""runPackageCommand\(b, ws, command, onLine\)""").findAll(coordinator).count()
        )
        assertTrue(
            "the runner must use the binder's streaming exec",
            coordinator.contains("b.execCommandStreaming(workspaceId, command, onLine = onLine).exitCode")
        )
    }

    @Test
    fun `install checks prerequisites before running the app command`() {
        val coordinator = src("service/installer/AppInstallCoordinator.kt")
        val prepare = coordinator.indexOf("prerequisites.prepare(b, ws, app, onLine)")
        val installCommand = coordinator.indexOf("runPackageCommand(b, ws, command, onLine)")

        assertTrue("install must call the prerequisite gate", prepare > 0)
        assertTrue(
            "the prerequisite gate must run before the app's install command",
            prepare < installCommand
        )
        assertTrue(
            "a failed prerequisite must terminate the job with its own message",
            coordinator.contains("is AppPrerequisiteManager.Outcome.Failed ->")
        )
    }

    @Test
    fun `update runs through the update manager and never writes an install marker`() {
        val coordinator = src("service/installer/AppInstallCoordinator.kt")

        assertTrue(
            "the coordinator must delegate updates to AppUpdateManager",
            coordinator.contains("updates.update(b, ws, app, minimumVersion, onLine)")
        )
        assertTrue(
            "an update leaves the app installed, so it must not write app.pending",
            coordinator.contains("JobState.Operation.UPDATE -> null")
        )
        assertTrue(
            "a self-updating install must verify its real version",
            coordinator.contains("verifyInstalledVersion(b, ws, app)")
        )
    }

    @Test
    fun `the binder forwards streaming exec to the container runtime`() {
        val binder = src("service/runtime/RuntimeBinder.kt")

        assertTrue(
            binder.contains(
                "containerRuntime.execStreaming(workspaceId, rootfsPath, command, timeoutSeconds, onLine)"
            )
        )
    }

    @Test
    fun `the runtime is the single queue entry for classified package commands`() {
        val runtime = src("service/runtime/container/PRootContainerRuntime.kt")

        assertTrue(
            "only classified, non-recovery exec may enter the queue",
            runtime.contains("!recoveryOwned && isPackageOperation(effectiveCommand)")
        )
        assertTrue(
            "the runtime must delegate classification to the shared classifier",
            runtime.contains("PackageOperationClassifier.isPackageOperation(command)")
        )
        assertTrue(
            "the queue scope is the canonical rootfs",
            runtime.contains("RootfsOperationIdentity.canonicalRootfs(rootfsPath)")
        )
        assertTrue(
            "the runtime must call the one coordinator",
            runtime.contains("packageOpCoordinator.runExclusiveControlled(")
        )
        assertTrue(
            "the canonical rootfs — not the workspace id — keys the queue",
            runtime.contains("scopeKey = scopeKey")
        )
    }

    @Test
    fun `the queue itself is keyed by the canonical rootfs scope`() {
        val queue = src("domain/packagemanager/PackageOperationCoordinator.kt")

        assertTrue(queue.contains("val mutex = lockFor(scopeKey)"))
        assertTrue(queue.contains("addWaiter(scopeKey, control)"))
        assertTrue(queue.contains("fun lockFor(scopeKey: String): Mutex"))
    }

    @Test
    fun `package manager operations carry their id into the same queue`() {
        val session = src("ui/screens/packagemanager/PackageOperationSession.kt")
        val runtime = src("service/runtime/container/PRootContainerRuntime.kt")
        val apt = src("domain/packagemanager/AptProvider.kt")

        assertTrue(
            "the session must launch providers with its operation id",
            session.contains("PackageOperationContext(operationId)")
        )
        assertTrue(
            "the runtime must adopt the context's operation id",
            runtime.contains("coroutineContext[PackageOperationContext]?.operationId")
        )
        assertTrue(
            "Package Manager providers must use the same streaming exec bridge",
            apt.contains("runtimeBinder.execCommandStreaming(workspaceId, command)")
        )
    }
}
