package com.fem.linexa.architecture

import java.io.File
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Workspace Permission Profiles, — wiring guard.
 *
 * The policy tests already pin what a profile means. This test pins the part
 * that can regress silently while every unit test stays green: a production
 * reader growing its own copy of the precedence rules, creation forgetting the
 * profile block, or a background import path starting to assign a profile it
 * cannot ask the user about.
 *
 * It reads the real sources rather than bytecode because the defect is textual:
 * an import plus a call to the legacy resolver.
 */
class WorkspaceAccessWiringSourceTest {

    private lateinit var moduleRoot: File

    @Before
    fun locateModuleRoot() {
        val marker = File("src/main/java/com/fem/linexa/domain/workspace/access/WorkspaceAccessPolicy.kt")
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, marker.path).exists()) {
                moduleRoot = dir
                return
            }
            dir = dir.parentFile
        }
        moduleRoot = File(".")
    }

    private fun source(path: String): String =
        File(moduleRoot, "src/main/java/com/fem/linexa/$path").readText()

    @Test
    fun theProfileAwareHelperDelegatesTheWholeDecisionToThePolicy() {
        val helper = source("data/WorkspaceFeatureResolution.kt")

        assertTrue(
            "the read helper must call the one authoritative resolver",
            helper.contains("WorkspaceAccessPolicy.resolve(")
        )
        assertTrue(
            "built-in defaults come from the production catalog",
            helper.contains("builtinDefaults = WorkspaceContent.builtinFeatureDefaults")
        )
        assertTrue(
            "a persisted Legacy map already contains archive defaults",
            helper.contains("archiveDefaults = emptyMap()")
        )
    }

    @Test
    fun everyProductionReaderUsesTheSingleProfileAwarePath() {
        val readers = listOf(
            "ui/screens/workspace/WorkspaceDetailViewModel.kt",
            "service/runtime/features/WorkspaceFeatureReconciler.kt",
            "service/runtime/policy/WorkspaceLaunchPolicyFactory.kt"
        )

        readers.forEach { path ->
            val text = source(path)
            assertTrue(
                "$path must resolve through WorkspaceFeatureResolution",
                text.contains("WorkspaceFeatureResolution.")
            )
            assertFalse(
                "$path must not import the legacy resolver",
                text.contains("import com.fem.linexa.data.resolveFeatureToggles")
            )
        }
    }

    @Test
    fun everyPRootLaunchPathConsumesTheSingleLaunchPolicy() {
        val runtime = source("service/runtime/container/PRootContainerRuntime.kt")

        assertTrue(
            "terminal, exec and daemon must all resolve the one policy",
            runtime.split("launchPolicyFactory.resolve(").size - 1 >= 3
        )
        assertTrue(
            "every buildLaunchSpec call must pass the resolved policy",
            runtime.split("launchPolicy = launchPolicy").size - 1 >= 3
        )
        assertTrue(
            "the guest filesystem probe must reuse the launch's policy",
            runtime.contains("probeGuestFilesystem(rootfsPath, spec, launchPolicy)")
        )
        listOf(
            "isSharedStorageEnabled(",
            "isPersistenceEnabled(",
            "isGpuEnabled("
        ).forEach { oldReader ->
            assertFalse(
                "the runtime must not keep a second launch-feature resolver ($oldReader)",
                runtime.contains(oldReader)
            )
        }

        val launcher = source("service/runtime/container/PRootLauncher.kt")
        assertTrue(
            "PRootLauncher must gate /mnt/shared on the policy",
            launcher.contains("launchPolicy?.sharedStorage")
        )
        assertTrue(
            "PRootLauncher must emit only validated policy binds",
            launcher.contains("launchPolicy?.extraBindMounts")
        )

        val verifier = source("service/installer/RootfsRuntimeVerifier.kt")
        assertTrue(
            "the installer smoke test must use the mandatory-binds-only policy",
            verifier.contains("WorkspaceLaunchPolicy.requiredOnly(workspaceId)")
        )
    }

    @Test
    fun customBindEnforcementUsesTheDomainResolverAndFailsClosed() {
        val factory = source("service/runtime/policy/WorkspaceLaunchPolicyFactory.kt")

        assertTrue(
            "the factory must delegate the whole decision to the domain resolver",
            factory.contains("WorkspaceFeatureResolution.resolve(metadata)")
        )
        assertTrue(
            "custom binds must be gated by the registry capability",
            factory.contains("WorkspaceCapability.CUSTOM_BIND_MOUNTS")
        )
        assertTrue(
            "a denied/unsupported bind decision must drop the bind",
            factory.contains("bindDecision.effective != EffectiveCapabilityState.ENABLED")
        )
        assertFalse(
            "the factory must not read the persisted toggle map directly",
            factory.contains("featureToggles[")
        )

        val policy = source("domain/workspace/access/WorkspaceAccessPolicy.kt")
        assertTrue(
            "the domain resolver remains the only PROFILE_POLICY owner",
            policy.contains("WorkspaceCapability.CUSTOM_BIND_MOUNTS")
        )
    }

    @Test
    fun execGpuEnvIsGatedByTheLaunchPolicy() {
        val runtime = source("service/runtime/container/PRootContainerRuntime.kt")
        val execBlock = runtime
            .substringAfter("override suspend fun exec(")
            .substringBefore("override suspend fun startDaemon(")

        assertTrue(
            "one-shot exec must only merge GPU env when the policy allows it",
            execBlock.contains("if (launchPolicy.gpu)")
        )
        assertTrue(
            "the GPU env source must still be envIfRunning",
            execBlock.contains("gpuSupervisor.envIfRunning(workspaceId)")
        )
        assertFalse(
            "exec must not resurrect the old per-feature GPU reader",
            execBlock.contains("isGpuEnabled(")
        )
    }

    @Test
    fun noUiOrRuntimeSourceCallsTheLegacyResolverDirectly() {
        val roots = listOf(
            File(moduleRoot, "src/main/java/com/fem/linexa/ui"),
            File(moduleRoot, "src/main/java/com/fem/linexa/service/runtime")
        )

        val offenders = roots
            .flatMap { root -> root.walkTopDown().filter { it.isFile && it.extension == "kt" } }
            .filter { file -> file.readText().contains("resolveFeatureToggles(") }
            .map { it.relativeTo(moduleRoot).path }
            .toList()

        assertTrue(
            "these readers duplicate the legacy precedence: $offenders",
            offenders.isEmpty()
        )
    }

    @Test
    fun interactiveCreationWritesTheAccessBlockThroughTheCodec() {
        val coordinator = source("service/installer/InstallCoordinator.kt")

        assertTrue(
            "the profile must be encoded by the codec, not hand-written keys",
            coordinator.contains("WorkspaceAccessPolicy.attributesFor(p.accessProfile)")
        )
        assertTrue(
            "a profiled install must not seed defaults into featureToggles",
            coordinator.contains("WorkspaceAccessPolicy.initialFeatureToggles(")
        )
        assertTrue(
            "the access attributes belong to the same row insert",
            coordinator.indexOf("WorkspaceAccessPolicy.attributesFor(p.accessProfile)") <
                coordinator.indexOf("repository.insert(metadata)")
        )
    }

    @Test
    fun backgroundImportAndDownloadRemainLegacy() {
        // Neither background path can ask the user for a profile, and an
        // export carries only rootfs + config.yaml. They must keep creating
        // pre-profile (Legacy) rows rather than inventing a default.
        listOf(
            "service/importservice/ImportService.kt",
            "service/distro/DownloadService.kt"
        ).forEach { path ->
            val text = source(path)
            assertFalse(
                "$path must not assign an access profile without user input",
                text.contains("WorkspaceAccessPolicy") ||
                    text.contains("WorkspaceAccessProfile") ||
                    text.contains("linexa.access")
            )
        }
    }
}
