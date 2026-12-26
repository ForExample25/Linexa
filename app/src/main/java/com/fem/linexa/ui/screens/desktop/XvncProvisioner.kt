package com.fem.linexa.ui.screens.desktop

import com.fem.linexa.domain.packagemanager.PackageManagerDetector

/**
 * Pure (JVM-testable) Xvnc provisioning logic for audit item 4.5.
 *
 * When `command -v Xvnc` fails in a workspace, the Desktop feature
 * auto-installs Xvnc through the guest's package manager instead of only
 * showing the `desktop_xvnc_missing` error string. Everything here is
 * deterministic string work (no Android/Application needed), mirroring the
 * `TmuxPersist`/`XKeysyms` convention, so the whole detection → command
 * mapping can be asserted in a plain JUnit test.
 *
 * Design notes:
 * - Detection is NOT implemented here. The probe commands and the
 *   probe-output → key decision are delegated to
 *   [PackageManagerDetector] (same as `SshdProvisioner`), so a workspace's
 *   real package manager (apt/apk/pacman/dnf/zypper) is resolved by exactly
 *   one implementation — including its os-release tie-break when a rootfs
 *   ships several managers — and the Package Manager screen, the SSH
 *  feature and the Desktop feature can never disagree. removed this
 *   object's former private probe/mapper. Only the key → Xvnc package
 *   mapping ([installCommand]) lives here.
 * - Every command is fully typed here (constant per distro, never user
 *  input), so nothing reaches `exec` unvalidated (shell-hardening:
 *   no string is ever built from a user-supplied value).
 * - The package names are the distro's actual Xvnc-providing package:
 *   Debian/Ubuntu `tigervnc-standalone-server`, Alpine `tigervnc-server`,
 *   Arch `tigervnc`, Fedora `tigervnc-server`, openSUSE `tigervnc`.
 */
object XvncProvisioner {

    /**
     * Probe that locates the guest's package managers (delegated to
     * [PackageManagerDetector.PROBE_COMMAND]; one `command -v` per supported
     * manager, `which`-free for BusyBox/Alpine — finding 036).
     */
    const val DETECT_PACKAGE_MANAGER_COMMAND = PackageManagerDetector.PROBE_COMMAND

    /** Probe that breaks ties when the guest ships several package managers. */
    const val DETECT_OS_RELEASE_COMMAND = PackageManagerDetector.OS_RELEASE_COMMAND

    /**
     * Resolves the canonical package-manager key from the two probe outputs,
     * or null when the guest has no supported package manager. Thin, pure
     * delegation to [PackageManagerDetector.resolve].
     *
     * Both outputs are required (no default for [osReleaseOutput]) so a
     * caller cannot silently skip the os-release tie-break.
     */
    fun packageManagerKey(probeOutput: String, osReleaseOutput: String): String? =
        PackageManagerDetector.resolve(probeOutput, osReleaseOutput)

    /**
     * The one-shot install command that brings Xvnc into the guest for the
     * given package-manager [key] (see [packageManagerKey]), or null for an
     * unsupported key. Includes the package manager's index refresh where
     * required (apt/pacman), so a fresh workspace with stale package lists
     * still resolves the package. Pacman uses `-Syu` rather than `-Sy` so
     * provisioning never creates an unsupported partial upgrade.
     */
    fun installCommand(packageManagerKey: String): String? = when (packageManagerKey) {
        KEY_APT -> "apt-get update && apt-get install -y tigervnc-standalone-server"
        KEY_APK -> "apk add --no-cache tigervnc-server"
        KEY_PACMAN -> "pacman -Syu --noconfirm tigervnc"
        KEY_DNF -> "dnf install -y tigervnc-server"
        KEY_ZYPPER -> "zypper --non-interactive install -y tigervnc"
        else -> null
    }

    /** Canonical package-manager keys — aliases of [PackageManagerDetector]'s, never redefined. */
    const val KEY_APT = PackageManagerDetector.KEY_APT
    const val KEY_APK = PackageManagerDetector.KEY_APK
    const val KEY_PACMAN = PackageManagerDetector.KEY_PACMAN
    const val KEY_DNF = PackageManagerDetector.KEY_DNF
    const val KEY_ZYPPER = PackageManagerDetector.KEY_ZYPPER
}
