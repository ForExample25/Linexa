package com.fem.linexa.service.runtime.container

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin for the capability-probe work: the Diagnostics addition must not
 * change production launch behaviour. It asserts the runtime seam, the single
 * PRoot binding, the existing LaunchSpec boundary and the PRoot argv/exec
 * shape are all still present and that the probe package did not leak into the
 * container seam.
 */
class PRootLaunchUnchangedProbeGuardTest {

    private fun source(path: String): String {
        var dir = File(".").absoluteFile
        while (dir.parentFile != null && !File(dir, "src/main/java/$path").isFile) {
            dir = dir.parentFile!!
        }
        val file = File(dir, "src/main/java/$path")
        assertTrue("source not found: $path", file.isFile)
        return file.readText()
    }

    @Test
    fun `container runtime remains a single implementation seam`() {
        val contract = source("com/fem/linexa/service/runtime/container/ContainerRuntime.kt")
        assertTrue("interface ContainerRuntime must remain", contract.contains("interface ContainerRuntime {"))
        assertTrue("openTerminal contract must remain", contract.contains("suspend fun openTerminal("))
        assertTrue("exec contract must remain", contract.contains("suspend fun exec("))
        assertTrue("recovery contract must remain", contract.contains("suspend fun startupRecoverySweep("))

        val module = source("com/fem/linexa/di/AppModule.kt")
        assertTrue(
            "PRoot must remain the only ContainerRuntime binding",
            module.contains("abstract fun bindContainerRuntime(impl: PRootContainerRuntime): ContainerRuntime")
        )
    }

    @Test
    fun `proot launcher keeps its launch spec and argv shape`() {
        val launcher = source("com/fem/linexa/service/runtime/container/PRootLauncher.kt")
        assertTrue("LaunchSpec boundary must remain", launcher.contains("data class LaunchSpec("))
        for (field in listOf("val executable: String", "val args: List<String>", "val env: Map<String, String>", "val workingDirectory: String")) {
            assertTrue("LaunchSpec field must remain: $field", launcher.contains(field))
        }
        assertTrue("rootfs argument must remain", launcher.contains("add(\"-r\")"))
        assertTrue("identity args must remain delegated", launcher.contains("identity.prootIdentityArgs"))
        assertTrue("policy must still be consumed", launcher.contains("launchPolicy"))
        val identity = source("com/fem/linexa/service/runtime/container/GuestIdentity.kt")
        assertTrue("emulated-root identity must remain", identity.contains("listOf(\"-0\")"))
        assertTrue("named identity flag must remain", identity.contains("\"--change-id=\$uid:\$gid\""))
    }

    @Test
    fun `runtime still builds the same guest command and single policy`() {
        val runtime = source("com/fem/linexa/service/runtime/container/PRootContainerRuntime.kt")
        assertTrue("guest shell command must remain", runtime.contains("command = listOf(\"/bin/sh\", \"-c\", effectiveCommand)"))
        assertTrue("launch spec construction must remain", runtime.contains("launcher.buildLaunchSpec("))
        assertTrue("single policy resolution must remain", runtime.contains("launchPolicyFactory.resolve("))
    }

    @Test
    fun `diagnostics probe did not leak into the container seam`() {
        val seam = listOf(
            "com/fem/linexa/service/runtime/container/ContainerRuntime.kt",
            "com/fem/linexa/service/runtime/container/PRootContainerRuntime.kt",
            "com/fem/linexa/service/runtime/container/PRootLauncher.kt",
            "com/fem/linexa/service/runtime/container/root/RootExecBridge.kt"
        )
        seam.forEach { path ->
            val text = source(path)
            assertFalse(
                "$path must not depend on the capability probe",
                text.contains("service.runtime.diagnostics") || text.contains("LinuxRuntimeCapabilityProbe")
            )
        }
    }
}
