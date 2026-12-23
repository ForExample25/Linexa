package com.fem.linexa.service.installer

import com.fem.linexa.domain.packagemanager.PackageManagerDetector
import com.fem.linexa.domain.packagemanager.PackageShell

/**
 * the pure vocabulary between a v2 application's free-form
 * `prerequisites` and the concrete package names a workspace's package
 * manager can install.
 *
 * ## Why a mapping table instead of running the catalog text
 *
 * `prerequisites` is intentionally distribution-neutral (`nodejs>=18`, `npm`,
 * `ripgrep`). It is NOT a shell command and the parser only guarantees a
 * bounded, control-character-free string — so it can never be interpolated
 * into a guest command. This object is the one place that turns each logical
 * name into a package the resolved manager actually knows, using a closed,
 * reviewed table per family (apt/apk/dnf/pacman). An unknown name or an
 * unsupported manager is a hard failure, never a guess: running the wrong
 * package name is worse than refusing the install.
 *
 * ## Version semantics
 *
 * Only the `>=` form is accepted (`nodejs>=18`, `nodejs>=18.19.1`). The
 * installed version is measured by the prerequisite's own executable
 * (`node --version`), not by the package manager's version string: the two
 * answer different questions, and the executable is what the app will run.
 * A version that cannot be measured counts as not verified, not as passing.
 */
object AppPrerequisites {

    /** One parsed prerequisite: logical [name] plus an optional minimum version. */
    data class Requirement(
        /** The exact catalog text, retained for failure messages. */
        val raw: String,
        /** Normalized logical name (`nodejs`, `npm`, …). */
        val name: String,
        /** Inclusive minimum, or null when only presence is required. */
        val minimumVersion: Version?,
        /** The declared version text (`18`, `18.19.1`), for display. */
        val minimumText: String?
    ) {
        val displayName: String get() = displayNameOf(name)

        /** `Node.js 18+` or `npm` — the phrase used in terminal messages. */
        val label: String
            get() = if (minimumText == null) displayName else "$displayName $minimumText+"
    }

    /** A numeric dotted version; missing components are zero. */
    data class Version(val major: Int, val minor: Int = 0, val patch: Int = 0) : Comparable<Version> {
        override fun compareTo(other: Version): Int {
            if (major != other.major) return major.compareTo(other.major)
            if (minor != other.minor) return minor.compareTo(other.minor)
            return patch.compareTo(other.patch)
        }

        override fun toString(): String = when {
            patch != 0 -> "$major.$minor.$patch"
            minor != 0 -> "$major.$minor"
            else -> "$major"
        }
    }

    /** The outcome of checking one requirement against a measured workspace. */
    enum class Status {
        /** Present and, when a minimum was declared, new enough. */
        READY,

        /** The mapped package is not installed. */
        NEEDS_INSTALL,

        /** The package is present but measured below the declared minimum. */
        VERSION_TOO_LOW,

        /** The version could not be measured, so it must not be treated as passing. */
        VERSION_UNMEASURED,

        /** No reviewed package mapping exists for this manager/name pair. */
        UNSUPPORTED
    }

    data class Evaluation(
        val status: Status,
        val packageName: String?,
        val measuredVersion: Version?
    )

    /**
     * Parses one catalog prerequisite. Accepts a safe token plus an optional
     * `>=` numeric minimum; anything else is null so the caller can refuse the
     * install with the exact offending text.
     */
    fun parse(raw: String): Requirement? {
        val trimmed = raw.trim()
        if (trimmed != raw) return null
        val match = REQUIREMENT.matchEntire(trimmed) ?: return null
        val name = match.groupValues[1].lowercase()
        val minimumText = match.groupValues[2].takeIf { it.isNotEmpty() }
        val minimum = if (minimumText == null) null else parseVersion(minimumText) ?: return null
        return Requirement(
            raw = raw,
            name = name,
            minimumVersion = minimum,
            minimumText = minimumText
        )
    }

    /** Every parseable requirement; invalid entries are omitted (see [parse]). */
    fun parseAll(declared: List<String>): List<Requirement> = declared.mapNotNull(::parse)

    /** The first declared entry [parse] rejects, or null when all parse. */
    fun firstInvalid(declared: List<String>): String? =
        declared.firstOrNull { parse(it) == null }

    /**
     * The package name [name] maps to under [providerKey], or null when the
     * pair is not in the reviewed table.
     *
     * Every returned name passes [PackageShell.isSafePackageName]; the table
     * is fixed, but the check keeps the "never interpolate unvalidated text"
     * rule true even if a future table entry is edited carelessly.
     */
    fun packageNameFor(providerKey: String, name: String): String? {
        val table = PACKAGES[providerKey.lowercase()] ?: return null
        return table[name.lowercase()]?.takeIf(PackageShell::isSafePackageName)
    }

    /** The executable that reports [name]'s version, or null when none exists. */
    fun executableFor(name: String): String? = EXECUTABLES[name.lowercase()]

    /** The one-shot version probe for [name], or null when there is none. */
    fun versionProbeCommand(name: String): String? {
        val executable = executableFor(name) ?: return null
        return if (AppInstallMeasurements.isSafeExecutable(executable)) {
            "$executable --version 2>&1"
        } else {
            null
        }
    }

    /** A user-facing label for a logical prerequisite name. */
    fun displayNameOf(name: String): String =
        DISPLAY_NAMES[name.lowercase()] ?: name

    /**
     * Checks one requirement without touching the guest.
     *
     * [versionOutput] is the raw output of [versionProbeCommand] or null when
     * it was not run / failed. It is only consulted once the mapped package is
     * present and the requirement declares a minimum.
     */
    fun evaluate(
        requirement: Requirement,
        providerKey: String,
        installedNames: Set<String>,
        versionOutput: String?
    ): Evaluation {
        val packageName = packageNameFor(providerKey, requirement.name)
            ?: return Evaluation(Status.UNSUPPORTED, null, null)
        if (packageName !in installedNames) {
            return Evaluation(Status.NEEDS_INSTALL, packageName, null)
        }
        val minimum = requirement.minimumVersion
            ?: return Evaluation(Status.READY, packageName, null)
        val measured = versionOutput?.let(::parseVersionOutput)
            ?: return Evaluation(Status.VERSION_UNMEASURED, packageName, null)
        return if (measured >= minimum) {
            Evaluation(Status.READY, packageName, measured)
        } else {
            Evaluation(Status.VERSION_TOO_LOW, packageName, measured)
        }
    }

    /** Parses `18`, `18.19` or `18.19.1`; null for anything else. */
    fun parseVersion(text: String): Version? {
        val parts = text.split('.')
        if (parts.isEmpty() || parts.size > 3) return null
        val numbers = parts.map { it.toIntOrNull() ?: return null }
        return Version(
            major = numbers[0],
            minor = numbers.getOrElse(1) { 0 },
            patch = numbers.getOrElse(2) { 0 }
        )
    }

    /**
     * The first dotted numeric version in a real version banner:
     * `v20.11.1`, `npm 10.2.4`, `GNU bash, version 5.2.15(1)-release`,
     * `ripgrep 14.1.0`. Returns null when the output carries no version.
     */
    fun parseVersionOutput(output: String): Version? {
        val match = VERSION_IN_OUTPUT.find(output) ?: return null
        return Version(
            major = match.groupValues[1].toIntOrNull() ?: return null,
            minor = match.groupValues[2].toIntOrNull() ?: return null,
            patch = match.groupValues[3].toIntOrNull() ?: 0
        )
    }

    // ── the reviewed package tables ─────────────────────────────────────────

    /**
     * Logical prerequisite → distro package name. `libstdc++` cannot be a
     * Kotlin identifier, so the map keys are strings; that is the catalog
     * spelling too.
     *
     * openSUSE/zypper is deliberately absent: no catalog branch targets it and
     * its package names were not verified for this table. A future zypper
     * catalog must add verified mappings here, not fall back to apt's names.
     */
    private val PACKAGES: Map<String, Map<String, String>> = mapOf(
        PackageManagerDetector.KEY_APT to mapOf(
            "nodejs" to "nodejs",
            "npm" to "npm",
            "ripgrep" to "ripgrep",
            "bash" to "bash",
            "curl" to "curl",
            "libgcc" to "libgcc-s1",
            "libstdc++" to "libstdc++6"
        ),
        PackageManagerDetector.KEY_APK to mapOf(
            "nodejs" to "nodejs",
            "npm" to "npm",
            "ripgrep" to "ripgrep",
            "bash" to "bash",
            "curl" to "curl",
            "libgcc" to "libgcc",
            "libstdc++" to "libstdc++"
        ),
        PackageManagerDetector.KEY_DNF to mapOf(
            "nodejs" to "nodejs",
            "npm" to "npm",
            "ripgrep" to "ripgrep",
            "bash" to "bash",
            "curl" to "curl",
            "libgcc" to "libgcc",
            "libstdc++" to "libstdc++"
        ),
        PackageManagerDetector.KEY_PACMAN to mapOf(
            "nodejs" to "nodejs",
            "npm" to "npm",
            "ripgrep" to "ripgrep",
            "bash" to "bash",
            "curl" to "curl",
            "libgcc" to "gcc-libs",
            "libstdc++" to "gcc-libs"
        )
    )

    /** Logical name → executable whose `--version` reports it. */
    private val EXECUTABLES: Map<String, String> = mapOf(
        "nodejs" to "node",
        "npm" to "npm",
        "ripgrep" to "rg",
        "bash" to "bash",
        "curl" to "curl"
    )

    private val DISPLAY_NAMES: Map<String, String> = mapOf(
        "nodejs" to "Node.js",
        "npm" to "npm",
        "ripgrep" to "ripgrep",
        "bash" to "Bash",
        "curl" to "curl",
        "libgcc" to "libgcc",
        "libstdc++" to "libstdc++"
    )

    private val REQUIREMENT = Regex("^([A-Za-z0-9][A-Za-z0-9+._-]*)(?:>=([0-9]+(?:\\.[0-9]+){0,2}))?$")

    private val VERSION_IN_OUTPUT = Regex("(?<![0-9])([0-9]{1,6})\\.([0-9]{1,6})(?:\\.([0-9]{1,6}))?")
}
