package com.fem.linexa.domain.launcher

import com.fem.linexa.domain.workspace.WorkspaceCapabilities
import com.fem.linexa.service.commands.QuickAppRequirement
import com.fem.linexa.service.commands.QuickCommandMeta
import com.fem.linexa.service.commands.QuickLibc
import java.util.Locale

/**
 * The guest facts an application's catalog metadata is checked against.
 *
 * Every field is **measured or unknown** — there is no "assume available":
 *
 *  - [arch] is the device ABI this build ships (`arm64-v8a` only).
 *  - [libc] is `null` when the workspace's distro is unknown or the catalog
 *    branch is portable (`common`); a null libc never produces a warning.
 *  - [desktopAvailable]/[gpuEnabled]/[sharedStorageEnabled] are `null` when the
 *    workspace has no measured signal. Only an explicit `false` is a warning.
 */
data class AppEnvironment(
    val arch: String = "aarch64",
    val libc: QuickLibc? = null,
    val desktopAvailable: Boolean? = null,
    val gpuEnabled: Boolean? = null,
    val sharedStorageEnabled: Boolean? = null,
    /**
     * the clipboard bridge's resolved toggle. `null` means unmeasured;
     * the AI-agent warning renders that as unknown, never as off.
     */
    val clipboardEnabled: Boolean? = null,
    /**
     * the notifications bridge's resolved toggle. Same unknown rule.
     */
    val notificationsEnabled: Boolean? = null
)

/**
 * One reason the current workspace may not run an app as its catalog metadata
 * declares. Arch/libc mismatches are **hard** (the binaries cannot run);
 * capability warnings are **soft** (the user can enable the capability).
 */
sealed interface AppCompatibilityIssue {
    /** The catalog declares only architectures this device does not provide. */
    data class UnsupportedArch(
        val required: List<String>,
        val actual: String
    ) : AppCompatibilityIssue

    /** The catalog declares a libc the workspace's distro does not use. */
    data class UnsupportedLibc(
        val required: List<QuickLibc>,
        val actual: QuickLibc
    ) : AppCompatibilityIssue

    /** A capability the app requires is explicitly unavailable here. */
    data class UnavailableCapability(
        val capability: WorkspaceCapabilities.Capability
    ) : AppCompatibilityIssue
}

/** The evaluated compatibility of one app; an empty list means nothing was disproved. */
data class AppCompatibility(
    val issues: List<AppCompatibilityIssue> = emptyList()
) {
    /**
     * True only for arch/libc mismatches — facts that cannot be fixed by a
     * workspace toggle. Capability warnings are reported but do not block.
     */
    val hasBlockingIssue: Boolean
        get() = issues.any {
            it is AppCompatibilityIssue.UnsupportedArch ||
                it is AppCompatibilityIssue.UnsupportedLibc
        }
}

/**
 * Pure mapping from schema-v2 catalog metadata to what the current workspace
 * can honestly say about an app.
 *
 * This is deliberately **display/warning only**: it never enables or
 * disables an install button, never picks another command, and never treats an
 * unmeasured capability as available or unavailable.
 */
object LauncherCompatibility {

    /**
     * The guest C library family for a catalog distro key. Returns null for
     * unknown/portable branches instead of guessing.
     */
    fun libcForDistribution(distroKey: String?): QuickLibc? =
        when (distroKey?.trim()?.lowercase(Locale.US)) {
            "alpine" -> QuickLibc.MUSL
            "ubuntu", "debian", "fedora", "arch" -> QuickLibc.GLIBC
            else -> null
        }

    /** Maps a catalog `meta.requires` token to the shared capability vocabulary. */
    fun capabilityFor(requirement: QuickAppRequirement): WorkspaceCapabilities.Capability =
        when (requirement) {
            QuickAppRequirement.NETWORK -> WorkspaceCapabilities.Capability.NETWORK
            QuickAppRequirement.ACCOUNT -> WorkspaceCapabilities.Capability.ACCOUNT
            QuickAppRequirement.DESKTOP -> WorkspaceCapabilities.Capability.DESKTOP
            QuickAppRequirement.GPU -> WorkspaceCapabilities.Capability.GPU
            QuickAppRequirement.STORAGE -> WorkspaceCapabilities.Capability.STORAGE
        }

    /**
     * Builds the environment from persisted workspace facts.
     *
     * `featureToggles` must be the defaults-merged map the workspace screen
     * renders: `storage` is on by default, while `gpu` and `desktop` are off
     * until enabled. [desktopAvailable] is the screen's resolved Desktop
     * signal, not an inference from the distro name.
     */
    fun environmentFor(
        distroKey: String?,
        featureToggles: Map<String, Boolean> = emptyMap(),
        desktopAvailable: Boolean? = null
    ): AppEnvironment = AppEnvironment(
        libc = libcForDistribution(distroKey),
        desktopAvailable = desktopAvailable,
        gpuEnabled = featureToggles[WorkspaceCapabilities.Capability.GPU.key],
        sharedStorageEnabled = featureToggles[WorkspaceCapabilities.Capability.STORAGE.key],
        // The clipboard/notification feature ids live on their provisioners;
        // this domain model deliberately uses the public feature vocabulary
        // rather than importing service.runtime.features. An absent key stays
        // null (unknown), which is what a preview or a stale caller gets.
        clipboardEnabled = featureToggles["clipboard"],
        notificationsEnabled = featureToggles["notifications"]
    )

    /**
     * Evaluates [meta] against [environment]. A null/absent [meta] (every v1
     * catalog entry) produces no issues and no invented facts.
     */
    fun evaluate(
        meta: QuickCommandMeta?,
        environment: AppEnvironment = AppEnvironment()
    ): AppCompatibility {
        if (meta == null) return AppCompatibility()
        val issues = buildList<AppCompatibilityIssue> {
            if (meta.arch.isNotEmpty() &&
                meta.arch.none { it.trim().equals(environment.arch, ignoreCase = true) }
            ) {
                add(AppCompatibilityIssue.UnsupportedArch(meta.arch, environment.arch))
            }
            val libc = environment.libc
            if (libc != null && meta.libc.isNotEmpty() && libc !in meta.libc) {
                add(AppCompatibilityIssue.UnsupportedLibc(meta.libc, libc))
            }
            val distinctCapabilities = meta.requires
                .map(::capabilityFor)
                .distinct()
            for (capability in distinctCapabilities) {
                val availability = when (capability) {
                    WorkspaceCapabilities.Capability.DESKTOP -> environment.desktopAvailable
                    WorkspaceCapabilities.Capability.GPU -> environment.gpuEnabled
                    WorkspaceCapabilities.Capability.STORAGE ->
                        environment.sharedStorageEnabled
                    // Network/account are person/guest facts this build does
                    // not measure; no warning, no pretend "available".
                    WorkspaceCapabilities.Capability.NETWORK,
                    WorkspaceCapabilities.Capability.ACCOUNT -> null
                }
                if (availability == false) {
                    add(AppCompatibilityIssue.UnavailableCapability(capability))
                }
            }
        }
        return AppCompatibility(issues)
    }
}
