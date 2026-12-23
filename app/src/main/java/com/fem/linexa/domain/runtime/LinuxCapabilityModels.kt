package com.fem.linexa.domain.runtime

import kotlinx.serialization.Serializable

/**
 * Typed outcomes for the read-only Linux runtime capability probe.
 *
 * The five values are deliberately distinct: a kernel feature that is present
 * is not a usable capability, a denial is not an unsupported syscall, and a
 * test that was not run must never be presented as a pass or a failure.
 */
enum class ProbeResult {
    /** The test was executed and demonstrated the capability. */
    PASS,

    /** The test was executed and demonstrated the capability is absent. */
    FAIL,

    /** The test was executed but a permission/policy gate denied it. */
    BLOCKED,

    /** The result could not be established safely or reliably. */
    UNKNOWN,

    /** The test was deliberately not run (e.g. privileged probe disabled). */
    NOT_TESTED
}

/** UI vocabulary. Never collapse UNKNOWN/NOT_TESTED into "unavailable". */
enum class CapabilityStatus {
    AVAILABLE,
    UNAVAILABLE,
    PERMISSION_DENIED,
    NOT_TESTED,
    UNKNOWN
}

enum class CleanupStatus {
    /** The test created no disposable resource. */
    NOT_REQUIRED,

    /** Every disposable resource created by the test was removed. */
    CLEAN,

    /** Cleanup was attempted but at least one resource could not be removed. */
    FAILED
}

enum class CapabilityGroup {
    ROOT,
    CHROOT,
    NAMESPACES,
    MOUNTS,
    CGROUPS,
    SECURITY
}

/**
 * One capability check. All fields are plain data so a report can be compared,
 * serialized and unit-tested without Android or the PRoot backend.
 */
@Serializable
data class CapabilityProbeResult(
    val capability: String,
    val group: CapabilityGroup,
    val method: String,
    val result: ProbeResult,
    val reason: String? = null,
    val executed: Boolean = false,
    val requiredPrivilege: String? = null,
    val cleanup: CleanupStatus = CleanupStatus.NOT_REQUIRED,
    val evidence: List<String> = emptyList(),
    val timestampMillis: Long = 0L
) {
    val status: CapabilityStatus
        get() = when (result) {
            ProbeResult.PASS -> CapabilityStatus.AVAILABLE
            ProbeResult.FAIL -> CapabilityStatus.UNAVAILABLE
            ProbeResult.BLOCKED -> CapabilityStatus.PERMISSION_DENIED
            ProbeResult.UNKNOWN -> CapabilityStatus.UNKNOWN
            ProbeResult.NOT_TESTED -> CapabilityStatus.NOT_TESTED
        }
}

/** Device facts reported as observed, never inferred when unavailable. */
@Serializable
data class ProbeDeviceFacts(
    val sdk: Int? = null,
    val abi: String? = null,
    val kernelRelease: String? = null,
    val effectiveUid: Int? = null,
    val effectiveGid: Int? = null,
    val selinuxStatus: String? = null,
    val seccompMode: String? = null,
    val noNewPrivs: String? = null,
    val effectiveCapabilities: String? = null,
    val cgroupVersion: String? = null
)

/**
 * The complete diagnostic report. [schema] lets a future reader reject a
 * report it cannot interpret instead of guessing.
 */
@Serializable
data class LinuxRuntimeCapabilityReport(
    val schema: Int = 1,
    val generatedAtMillis: Long = 0L,
    val device: ProbeDeviceFacts = ProbeDeviceFacts(),
    val results: List<CapabilityProbeResult> = emptyList()
) {
    fun resultsFor(group: CapabilityGroup): List<CapabilityProbeResult> =
        results.filter { it.group == group }

    /**
     * Honest roll-up for a group: an unknown or untested sub-check prevents an
     * "available" headline even when another sub-check passed.
     */
    fun groupStatus(group: CapabilityGroup): CapabilityStatus {
        val groupResults = resultsFor(group)
        if (groupResults.isEmpty()) return CapabilityStatus.NOT_TESTED
        if (groupResults.all { it.result == ProbeResult.PASS }) return CapabilityStatus.AVAILABLE
        if (groupResults.any { it.result == ProbeResult.BLOCKED }) return CapabilityStatus.PERMISSION_DENIED
        if (groupResults.any { it.result == ProbeResult.UNKNOWN }) return CapabilityStatus.UNKNOWN
        if (groupResults.any { it.result == ProbeResult.NOT_TESTED }) return CapabilityStatus.NOT_TESTED
        return CapabilityStatus.UNAVAILABLE
    }

    /** Plain-text export. Kept deterministic so it can be pinned in tests. */
    fun toPlainText(): String = buildString {
        appendLine("=== Linux Runtime Capability Check ===")
        appendLine("Generated: $generatedAtMillis (epoch ms)")
        appendLine("SDK: ${device.sdk ?: "unavailable"}; ABI: ${device.abi ?: "unavailable"}")
        appendLine("Kernel: ${device.kernelRelease ?: "unavailable"}")
        appendLine("UID/GID: ${device.effectiveUid ?: "unavailable"}/${device.effectiveGid ?: "unavailable"}")
        appendLine("SELinux: ${device.selinuxStatus ?: "unavailable"}")
        appendLine("Seccomp: ${device.seccompMode ?: "unavailable"}; no_new_privs: ${device.noNewPrivs ?: "unavailable"}")
        appendLine("CapEff: ${device.effectiveCapabilities ?: "unavailable"}")
        appendLine("Cgroup: ${device.cgroupVersion ?: "unavailable"}")
        appendLine("A successful probe does not guarantee a complete Linux container runtime.")
        for (group in CapabilityGroup.entries) {
            val groupResults = resultsFor(group)
            if (groupResults.isEmpty()) continue
            appendLine()
            appendLine("--- ${group.name} (${groupStatus(group)}) ---")
            for (r in groupResults) {
                appendLine("${r.capability}: ${r.result} (${r.status})")
                appendLine("  method: ${r.method}")
                appendLine("  executed: ${r.executed}; cleanup: ${r.cleanup}")
                r.requiredPrivilege?.let { appendLine("  requires: $it") }
                r.reason?.let { appendLine("  reason: $it") }
                r.evidence.forEach { appendLine("  evidence: $it") }
                appendLine("  at: ${r.timestampMillis}")
            }
        }
    }
}
