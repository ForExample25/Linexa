package com.fem.linexa.domain.packagemanager

import com.fem.linexa.domain.launcher.LauncherApp
import com.fem.linexa.domain.launcher.LauncherApps
import com.fem.linexa.service.commands.QuickCommandsCatalogLoader
import com.fem.linexa.service.commands.QuickCommandsResolver
import com.fem.linexa.service.installer.AppInstallMeasurements
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * the Apps catalog and the package queue must agree about what a
 * package operation is.
 *
 * `AppInstallCoordinator` sends the catalog's own install/remove command
 * through the streaming exec bridge, where `PackageOperationClassifier`
 * decides whether the command enters `PackageOperationCoordinator`. This test
 * runs the real shipped catalog through the real resolver/`LauncherApps`
 * pipeline and pins the only apps whose install/remove deliberately stays
 * OUTSIDE the queue:
 *
 *  - `pycharm` downloads a tarball into `/opt` (no dpkg/apt involvement);
 *  - `claude-code` installs itself through npm's global store and removes
 *  itself the same way. Since its Node/npm prerequisites are installed
 *    by `AppPrerequisiteManager` through the package queue *before* the app
 *    command runs, so the npm-only app command itself is outside the queue.
 *
 * Neither can fight dpkg for `package.lock`. Every other catalog
 * install/remove names a package manager and is therefore serialized. A new
 * bypass has to be added here consciously — that is the point of the exact
 * map assertion.
 */
class LauncherCatalogQueueCoverageTest {

    private val loader = QuickCommandsCatalogLoader {
        File("src/main/assets/commands/quick_commands.yaml").readBytes()
    }
    private val resolver = QuickCommandsResolver(loader)

    private fun allApps(): List<LauncherApp> {
        val catalog = requireNotNull(loader.catalog()) { "the shipped catalog must parse" }
        val out = LinkedHashMap<String, LauncherApp>()
        for ((distro, branch) in catalog.distributions) {
            for (app in LauncherApps.fromCatalog(resolver.resolve(distro, null))) {
                out[app.id] = app
            }
            for (selector in branch.versions.keys) {
                for (app in LauncherApps.fromCatalog(resolver.resolve(distro, selector))) {
                    out.putIfAbsent(app.id, app)
                }
            }
        }
        return out.values.toList()
    }

    @Test
    fun `the shipped catalog yields installable apps through the real pipeline`() {
        val apps = allApps()
        assertTrue("the catalog must expose apps", apps.size >= 30)
        assertTrue(apps.any { it.installCommand != null })
        assertTrue(apps.any { it.removeCommand != null })
    }

    @Test
    fun `only declared non-package paths bypass the queue`() {
        val declaredBypass = mapOf(
            "builtin:claude-code" to setOf("install", "remove", "update"),
            "builtin:pycharm" to setOf("install", "remove")
        )

        val actual = LinkedHashMap<String, MutableSet<String>>()
        for (app in allApps()) {
            app.installCommand?.let { command ->
                if (!PackageOperationClassifier.isPackageOperation(command)) {
                    actual.getOrPut(app.id) { linkedSetOf() } += "install"
                }
            }
            app.removeCommand?.let { command ->
                if (!PackageOperationClassifier.isPackageOperation(command)) {
                    actual.getOrPut(app.id) { linkedSetOf() } += "remove"
                }
            }
            app.updateCommand?.let { command ->
                if (!PackageOperationClassifier.isPackageOperation(command)) {
                    actual.getOrPut(app.id) { linkedSetOf() } += "update"
                }
            }
        }

        assertEquals(
            "a catalog install/remove that skips the package queue needs an explicit, reviewed reason",
            declaredBypass,
            actual.mapValues { it.value.toSet() }
        )
    }

    @Test
    fun `every package manager spelled by the catalog is one the classifier knows`() {
        // Guards against the catalog adopting a manager (yum, npm, …) that the
        // runtime would not serialize: only the documented mutating set may
        // appear in install/remove/update commands outside the declared bypasses.
        val known = PackageOperationClassifier.PACKAGE_MANAGER_COMMANDS
        val installed = allApps()
            .flatMap { listOfNotNull(it.installCommand, it.removeCommand, it.updateCommand) }
            .filter { PackageOperationClassifier.isPackageOperation(it) }
        assertTrue("queued catalog commands must exist", installed.isNotEmpty())
        for (command in installed) {
            assertTrue(
                "a queued catalog command must name a classifier-known manager: $command",
                command.split(Regex("\\s+")).any { it.substringAfterLast('/') in known }
            )
        }
    }

    @Test
    fun `every app with an update command has a safe executable to verify`() {
        val apps = allApps()
        val claude = apps.first { it.id == "builtin:claude-code" }
        assertEquals(
            "P4-05: Claude Code updates itself through its reviewed npm command",
            "npm install -g @anthropic-ai/claude-code@latest",
            claude.updateCommand
        )

        for (app in apps.filter { it.updateCommand != null }) {
            assertTrue(
                "${app.id} declares an update command without a safe launch executable; " +
                    "its version could never be verified",
                app.verificationExecutables.any(AppInstallMeasurements::isSafeExecutable)
            )
        }
    }
}
