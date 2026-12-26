package com.fem.linexa.ui.screens.desktop

import com.fem.linexa.domain.packagemanager.PackageManagerDetector
import com.fem.linexa.service.runtime.features.SshdProvisioner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM tests for the pure Xvnc-provisioning logic (audit item 4.5).
 *
 * These pin the guest package-manager detection → install-command mapping so
 * a workspace's real package manager (apt/apk/pacman/dnf) always resolves to
 * the correct Xvnc package, and an unsupported/empty probe fails closed to
 * "no supported package manager" (which the UI surfaces as the install
 * instruction error instead of a wrong distro command).
 *
 * detection itself is delegated to [PackageManagerDetector]; the
 * detection tests below therefore assert delegation and parity (one
 * implementation, no private copy) rather than a private probe string.
 */
class XvncProvisionerTest {

    // detection is delegated, not duplicated ──

    @Test
    fun probeCommandsAreTheCanonicalDetectorsNotACopy() {
        assertEquals(PackageManagerDetector.PROBE_COMMAND, XvncProvisioner.DETECT_PACKAGE_MANAGER_COMMAND)
        assertEquals(PackageManagerDetector.OS_RELEASE_COMMAND, XvncProvisioner.DETECT_OS_RELEASE_COMMAND)
    }

    @Test
    fun keysAreTheCanonicalDetectorKeys() {
        assertEquals(PackageManagerDetector.KEY_APT, XvncProvisioner.KEY_APT)
        assertEquals(PackageManagerDetector.KEY_APK, XvncProvisioner.KEY_APK)
        assertEquals(PackageManagerDetector.KEY_PACMAN, XvncProvisioner.KEY_PACMAN)
        assertEquals(PackageManagerDetector.KEY_DNF, XvncProvisioner.KEY_DNF)
        assertEquals(PackageManagerDetector.KEY_ZYPPER, XvncProvisioner.KEY_ZYPPER)
    }

    /**
     * Drift guard: every manager the canonical detector can return must have
     * an Xvnc install command here, or adding a manager to the detector would
     * silently turn Desktop auto-install into "unsupported".
     */
    @Test
    fun everyDetectableManagerHasAnXvncInstallCommand() {
        PackageManagerDetector.supportedKeys.forEach { key ->
            assertNotNull("no Xvnc install command for detector key '$key'", XvncProvisioner.installCommand(key))
        }
    }

    /**
     * Parity table: Xvnc, SSH and the Package Manager screen's detector must
     * give the same answer for the same guest — including multi-manager
     * rootfs images and the no-os-release case.
     */
    @Test
    fun resolutionMatchesTheCanonicalDetectorAndSshForTheSameGuest() {
        val cases = listOf(
            "/usr/bin/apt-get" to "",
            "/sbin/apk" to "",
            "/usr/bin/pacman" to "",
            "/usr/bin/dnf" to "",
            "/usr/bin/zypper" to "",
            "/usr/bin/apt-get\n/usr/bin/dnf" to "ID=fedora",
            "/usr/bin/apt-get\n/usr/bin/dnf" to "ID=ubuntu\nID_LIKE=debian",
            "/usr/bin/pacman\n/sbin/apk" to "",
            "/usr/bin/apt-get\n/usr/bin/apt-get" to "",
            "" to "ID=debian",
            "/usr/bin/emerge" to ""
        )
        cases.forEach { (probe, osRelease) ->
            val expected = PackageManagerDetector.resolve(probe, osRelease)
            assertEquals("xvnc vs detector for '$probe' / '$osRelease'", expected, XvncProvisioner.packageManagerKey(probe, osRelease))
            assertEquals("xvnc vs ssh for '$probe' / '$osRelease'", SshdProvisioner.packageManagerKey(probe, osRelease), XvncProvisioner.packageManagerKey(probe, osRelease))
        }
    }

    @Test
    fun multiplePackageManagersAreBrokenByOsReleaseNotProbeOrder() {
        val probe = "/usr/bin/apt-get\n/usr/bin/dnf"
        assertEquals(XvncProvisioner.KEY_DNF, XvncProvisioner.packageManagerKey(probe, "ID=fedora"))
        assertEquals(XvncProvisioner.KEY_APT, XvncProvisioner.packageManagerKey(probe, "ID=ubuntu\nID_LIKE=debian"))
    }

    // ── single-manager behaviour preserved (every supported distro family) ──

    @Test
    fun aptGetProbeResolvesToAptKeyAndDebianPackage() {
        assertEquals(XvncProvisioner.KEY_APT, XvncProvisioner.packageManagerKey("/usr/bin/apt-get", ""))
        assertEquals(
            "apt-get update && apt-get install -y tigervnc-standalone-server",
            XvncProvisioner.installCommand(XvncProvisioner.KEY_APT)
        )
    }

    @Test
    fun bareAptGetProbeAlsoResolvesByBasename() {
        assertEquals(XvncProvisioner.KEY_APT, XvncProvisioner.packageManagerKey("apt-get", ""))
    }

    @Test
    fun apkProbeResolvesToAlpinePackage() {
        assertEquals(XvncProvisioner.KEY_APK, XvncProvisioner.packageManagerKey("/sbin/apk", ""))
        assertEquals(
            "apk add --no-cache tigervnc-server",
            XvncProvisioner.installCommand(XvncProvisioner.KEY_APK)
        )
    }

    @Test
    fun pacmanProbeResolvesToArchPackage() {
        assertEquals(XvncProvisioner.KEY_PACMAN, XvncProvisioner.packageManagerKey("/usr/bin/pacman", ""))
        assertEquals(
            "pacman -Syu --noconfirm tigervnc",
            XvncProvisioner.installCommand(XvncProvisioner.KEY_PACMAN)
        )
    }

    @Test
    fun dnfProbeResolvesToFedoraPackage() {
        assertEquals(XvncProvisioner.KEY_DNF, XvncProvisioner.packageManagerKey("/usr/bin/dnf", ""))
        assertEquals(
            "dnf install -y tigervnc-server",
            XvncProvisioner.installCommand(XvncProvisioner.KEY_DNF)
        )
    }

    @Test
    fun zypperProbeResolvesToOpenSusePackage() {
        assertEquals(XvncProvisioner.KEY_ZYPPER, XvncProvisioner.packageManagerKey("/usr/bin/zypper", ""))
        assertEquals(
            "zypper --non-interactive install -y tigervnc",
            XvncProvisioner.installCommand(XvncProvisioner.KEY_ZYPPER)
        )
    }

    @Test
    fun unknownOrBlankProbeFailsClosed() {
        assertNull(XvncProvisioner.packageManagerKey("", ""))
        assertNull(XvncProvisioner.packageManagerKey("   ", ""))
        assertNull(XvncProvisioner.packageManagerKey("   \n  ", "ID=debian"))
        assertNull(XvncProvisioner.packageManagerKey("/usr/bin/emerge", ""))
        assertNull(XvncProvisioner.packageManagerKey("not-a-package-manager", ""))
    }

    @Test
    fun unknownKeyHasNoInstallCommand() {
        assertNull(XvncProvisioner.installCommand("emerge"))
        assertNull(XvncProvisioner.installCommand(""))
    }
}
