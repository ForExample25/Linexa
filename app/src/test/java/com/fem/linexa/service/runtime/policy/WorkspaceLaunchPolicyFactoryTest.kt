package com.fem.linexa.service.runtime.policy

import com.fem.linexa.domain.workspace.BindMount
import com.fem.linexa.domain.workspace.WorkspaceMetadata
import com.fem.linexa.domain.workspace.access.EffectiveCapabilityState
import com.fem.linexa.domain.workspace.access.ProfileSource
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.domain.workspace.access.WorkspaceCapability
import com.fem.linexa.service.runtime.features.FeatureSettings
import com.fem.linexa.test.support.InMemoryWorkspaceRepository
import com.fem.linexa.test.support.buildWorkspaceMetadata
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Workspace Permission Profiles, — [WorkspaceLaunchPolicyFactory].
 *
 * The factory is the ONE place a launch turns persisted metadata + the
 * requested `config.yaml` binds into a [WorkspaceLaunchPolicy]. These tests
 * pin the contracts the runtime depends on:
 *
 *  - Legacy keeps the historical built-in/persisted merge (no automatic
 *    profile assignment, no metadata rewrite);
 *  - Restricted/Recommended/Extended resolve their profile defaults through
 *    the domain resolver, and a persisted toggle can never bypass a
 *    `PROFILE_POLICY` capability such as custom binds;
 *  - only a capability-enabled bind list reaches [BindPathPolicy], and a
 *    mixed list keeps the valid entries;
 *  - a metadata read failure fails closed with a typed ERROR diagnostic.
 */
class WorkspaceLaunchPolicyFactoryTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var root: File
    private lateinit var allowedRoot: File
    private lateinit var repository: InMemoryWorkspaceRepository
    private lateinit var factory: WorkspaceLaunchPolicyFactory

    @Before
    fun setUp() {
        root = tmp.newFolder("launch-policy")
        allowedRoot = File(root, "external/shared").apply { mkdirs() }
        repository = InMemoryWorkspaceRepository()
        factory = WorkspaceLaunchPolicyFactory(
            workspaceRepository = repository,
            bindPathPolicy = BindPathPolicy(
                allowedBindRoot = allowedRoot,
                appPrivateRoots = listOf(File(root, "files")),
                workspacesRoot = File(root, "files/workspaces")
            )
        )
    }

    private fun metadata(
        id: String = "ws-1",
        profile: WorkspaceAccessProfile? = null,
        featureToggles: Map<String, Boolean> = emptyMap(),
        attributes: Map<String, String> = emptyMap()
    ): WorkspaceMetadata = buildWorkspaceMetadata(
        id = id,
        featureToggles = featureToggles,
        attributes = attributes + (profile?.let { WorkspaceAccessPolicy.attributesFor(it) } ?: emptyMap())
    )

    private fun validBind(name: String = "project"): BindMount {
        val source = File(allowedRoot, name).apply { mkdirs() }
        return BindMount(host = source.absolutePath, guest = "/mnt/$name")
    }

    private fun canonical(bind: BindMount): BindMount = BindMount(
        host = File(bind.host).toPath().toRealPath().toString(),
        guest = bind.guest
    )

    private fun resolve(
        workspaceId: String = "ws-1",
        binds: List<BindMount> = emptyList(),
        persistenceRequest: Boolean = false
    ): WorkspaceLaunchPolicy = runBlocking {
        factory.resolve(workspaceId, binds, persistenceRequest)
    }

    @Test
    fun aLegacyWorkspaceKeepsTheHistoricalDefaults() {
        repository.add(buildWorkspaceMetadata("ws-1"))

        val policy = resolve()

        assertEquals(WorkspaceAccessProfile.LEGACY, policy.profile)
        assertEquals(ProfileSource.ABSENT, policy.profileSource)
        assertTrue("Legacy keeps storage on by default", policy.sharedStorage)
        assertFalse("GPU stays off by default", policy.gpu)
        assertFalse("Persistence is an explicit opt-in", policy.persistence)
        assertTrue(policy.extraBindMounts.isEmpty())
        assertFalse("normal disabled-by-default INFO must not degrade", policy.degraded)
    }

    @Test
    fun aMissingWorkspaceRowResolvesAsLegacyNotAsAFailure() {
        val policy = resolve(workspaceId = "never-installed")

        assertEquals(WorkspaceAccessProfile.LEGACY, policy.profile)
        assertEquals(ProfileSource.ABSENT, policy.profileSource)
        assertTrue(policy.sharedStorage)
        assertFalse(
            "a missing row is the historical path, not a policy failure",
            policy.diagnostics.any { it.severity == LaunchDiagnosticSeverity.ERROR }
        )
    }

    @Test
    fun restrictedDisablesSharedStorageAndDeniesEveryCustomBind() {
        repository.add(metadata(profile = WorkspaceAccessProfile.RESTRICTED))
        val requested = validBind()

        val policy = resolve(binds = listOf(requested))

        assertFalse(policy.sharedStorage)
        assertTrue("Restricted must not accept a custom bind", policy.extraBindMounts.isEmpty())
        assertTrue(
            "the storage denial is a normal profile state",
            policy.diagnostics.any {
                it.code == LaunchDiagnosticCode.SHARED_STORAGE_DISABLED &&
                    it.severity == LaunchDiagnosticSeverity.INFO
            }
        )
        val denied = policy.diagnostics.single { it.code == LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE }
        assertEquals(0, denied.bindIndex)
        assertEquals("/mnt/project", denied.guestPath)
        assertTrue("a denied bind degrades the workspace", policy.degraded)
    }

    @Test
    fun recommendedAcceptsAValidatedBindInsideTheAllowlist() {
        repository.add(metadata(profile = WorkspaceAccessProfile.RECOMMENDED))
        val requested = validBind()

        val policy = resolve(binds = listOf(requested))

        assertTrue(policy.sharedStorage)
        assertEquals(listOf(canonical(requested)), policy.extraBindMounts)
        assertFalse(
            "a valid bind must not produce a bind diagnostic",
            policy.diagnostics.any { it.code.name.startsWith("BIND_") }
        )
    }

    @Test
    fun extendedAcceptsTheSameAllowlistedBindAsRecommended() {
        repository.add(metadata(profile = WorkspaceAccessProfile.EXTENDED))

        val policy = resolve(binds = listOf(validBind("shared-project")))

        assertEquals(WorkspaceAccessProfile.EXTENDED, policy.profile)
        assertEquals(1, policy.extraBindMounts.size)
        assertEquals("/mnt/shared-project", policy.extraBindMounts.single().guest)
    }

    @Test
    fun aPersistedToggleCannotBypassTheCustomBindProfilePolicy() {
        // `storage` is a legitimate FEATURE_TOGGLE and may be turned on even in
        // Restricted. `custom_bind_mounts` is PROFILE_POLICY and has no toggle;
        // an unknown persisted key with that name must not grant it.
        repository.add(
            metadata(
                profile = WorkspaceAccessProfile.RESTRICTED,
                featureToggles = mapOf(
                    "storage" to true,
                    "custom_bind_mounts" to true
                )
            )
        )

        val policy = resolve(binds = listOf(validBind()))

        assertTrue("the explicit storage override still works", policy.sharedStorage)
        assertTrue("custom binds stay denied by the profile", policy.extraBindMounts.isEmpty())
        assertTrue(
            policy.diagnostics.any { it.code == LaunchDiagnosticCode.BIND_DENIED_BY_PROFILE }
        )
        assertTrue(
            "the unknown toggle is reported, never honored",
            policy.diagnostics.any {
                it.code == LaunchDiagnosticCode.ACCESS_POLICY_DIAGNOSTIC &&
                    it.detailCode == "UNKNOWN_FEATURE_OVERRIDE"
            }
        )
    }

    @Test
    fun aMixedBindListKeepsTheValidEntryAndDropsOnlyTheUnsafeOne() {
        repository.add(metadata(profile = WorkspaceAccessProfile.RECOMMENDED))
        val valid = validBind()
        val unsafe = BindMount(host = "/proc/self", guest = "/mnt/proc")

        val policy = resolve(binds = listOf(unsafe, valid))

        assertEquals(listOf(canonical(valid)), policy.extraBindMounts)
        val rejected = policy.diagnostics.single { it.code == LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT }
        assertEquals(0, rejected.bindIndex)
        assertEquals("/mnt/proc", rejected.guestPath)
        assertTrue(policy.degraded)
    }

    @Test
    fun legacyValidatesBindPathsInsteadOfAcceptingEveryHistoricalPath() {
        repository.add(buildWorkspaceMetadata("ws-1"))
        val valid = validBind()
        val unsafe = BindMount(host = "/proc/self", guest = "/mnt/proc")

        val policy = resolve(binds = listOf(valid, unsafe))

        assertEquals(
            "a safe historical bind still works",
            listOf(canonical(valid)),
            policy.extraBindMounts
        )
        assertTrue(
            "an arbitrary host bind is rejected explicitly",
            policy.diagnostics.any { it.code == LaunchDiagnosticCode.BIND_SOURCE_DENIED_ROOT }
        )
    }

    @Test
    fun persistenceComesFromTheSameFeatureSettingsAttributeTheUiWrites() {
        repository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(FeatureSettings.KEY_TERMINAL_PERSISTENCE to "true")
            )
        )

        assertTrue(resolve().persistence)
    }

    @Test
    fun aPerLaunchPersistenceRequestEnablesTmuxWithoutAWorkspaceOptIn() {
        repository.add(buildWorkspaceMetadata("ws-1"))

        assertFalse("the workspace still has no opt-in", resolve().persistence)
        assertTrue(
            "P5-05's per-app request is additive",
            resolve(persistenceRequest = true).persistence
        )
    }

    @Test
    fun aPerLaunchRequestCannotDisableTheWorkspaceOptIn() {
        repository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(FeatureSettings.KEY_TERMINAL_PERSISTENCE to "true")
            )
        )

        assertTrue(
            "false means 'no extra request', never 'turn the workspace opt-in off'",
            resolve(persistenceRequest = false).persistence
        )
    }

    @Test
    fun gpuFollowsTheProfileDefaultAndAnExplicitPersistedOverride() {
        repository.add(metadata(profile = WorkspaceAccessProfile.RECOMMENDED))
        assertFalse(resolve().gpu)

        repository.add(
            metadata(
                profile = WorkspaceAccessProfile.RECOMMENDED,
                featureToggles = mapOf("gpu" to true)
            )
        )
        assertTrue(resolve().gpu)
    }

    @Test
    fun anUnknownProfileIsCarriedAsATypedDiagnosticAndResolvesAsLegacy() {
        repository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = mapOf(
                    "linexa.access.schema" to "1",
                    "linexa.access.profile" to "superuser"
                )
            )
        )

        val policy = resolve()

        assertEquals(WorkspaceAccessProfile.LEGACY, policy.profile)
        assertEquals(ProfileSource.UNKNOWN_PROFILE, policy.profileSource)
        assertTrue(
            policy.diagnostics.any {
                it.code == LaunchDiagnosticCode.ACCESS_POLICY_DIAGNOSTIC &&
                    it.detailCode == "UNKNOWN_PROFILE"
            }
        )
        assertTrue(policy.degraded)
    }

    @Test
    fun aNormalProfiledWorkspaceIsNotDegraded() {
        repository.add(metadata(profile = WorkspaceAccessProfile.RECOMMENDED))

        val policy = resolve()

        assertFalse(
            "storage on + GPU disabled by default is a normal state",
            policy.degraded
        )
        assertTrue(
            policy.diagnostics.any {
                it.code == LaunchDiagnosticCode.GPU_DISABLED &&
                    it.severity == LaunchDiagnosticSeverity.INFO
            }
        )
    }

    @Test
    fun aMetadataReadFailureFailsClosed() {
        val failing = object : InMemoryWorkspaceRepository() {
            override suspend fun getById(id: String): WorkspaceMetadata? =
                throw IllegalStateException("database unavailable")
        }
        val failingFactory = WorkspaceLaunchPolicyFactory(
            workspaceRepository = failing,
            bindPathPolicy = BindPathPolicy(
                allowedBindRoot = allowedRoot,
                appPrivateRoots = listOf(File(root, "files")),
                workspacesRoot = File(root, "files/workspaces")
            )
        )

        val policy = runBlocking {
            failingFactory.resolve("ws-1", listOf(validBind()))
        }

        assertFalse(policy.sharedStorage)
        assertFalse(policy.gpu)
        assertFalse(policy.persistence)
        assertTrue("no bind may survive a failed metadata read", policy.extraBindMounts.isEmpty())
        assertTrue(
            policy.diagnostics.any {
                it.code == LaunchDiagnosticCode.POLICY_RESOLUTION_FAILED &&
                    it.severity == LaunchDiagnosticSeverity.ERROR
            }
        )
        assertTrue(policy.degraded)
    }

    @Test
    fun theRequiredOnlyPolicyCarriesNoOptionalPermission() {
        val policy = WorkspaceLaunchPolicy.requiredOnly("ws-1")

        assertFalse(policy.sharedStorage)
        assertTrue(policy.extraBindMounts.isEmpty())
        assertFalse(policy.persistence)
        assertFalse(policy.gpu)
        assertFalse(policy.degraded)
        assertEquals(WorkspaceAccessProfile.LEGACY, policy.profile)
    }

    @Test
    fun theSharedStorageDecisionIsTheSameOneTheDomainResolverExposes() {
        repository.add(
            metadata(
                profile = WorkspaceAccessProfile.RECOMMENDED,
                featureToggles = mapOf("storage" to false)
            )
        )

        val policy = resolve()
        val resolved = com.fem.linexa.data.WorkspaceFeatureResolution.resolve(
            repository.getByIdBlocking("ws-1")
        )

        assertFalse(policy.sharedStorage)
        assertEquals(
            EffectiveCapabilityState.DISABLED_BY_USER,
            resolved.decisions.getValue(WorkspaceCapability.SHARED_STORAGE).effective
        )
    }
}

/** Small synchronous bridge for the one assertion that compares both paths. */
private fun InMemoryWorkspaceRepository.getByIdBlocking(id: String): WorkspaceMetadata? =
    runBlocking { getById(id) }
