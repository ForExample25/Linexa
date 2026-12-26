package com.fem.linexa.service.runtime.container

import com.fem.linexa.core.logging.DebugCapture
import com.fem.linexa.domain.runtime.DEFAULT_TERMINAL_ID
import com.fem.linexa.domain.workspace.access.WorkspaceAccessPolicy
import com.fem.linexa.domain.workspace.access.WorkspaceAccessProfile
import com.fem.linexa.test.support.FakeProot
import com.fem.linexa.test.support.ProotRuntimeTestHarness
import com.fem.linexa.test.support.buildWorkspaceMetadata
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * Workspace Permission Profiles, — runtime enforcement through the REAL
 * [PRootContainerRuntime] against the fake PRoot stand-in ([FakeProot]).
 *
 * The launch-policy unit tests prove the decision; these prove the wiring:
 * every production launch path (interactive terminal, one-shot exec, guest
 * daemon/desktop host and the forensic guest probe) consumes the SAME policy,
 * a rejected bind never reaches argv, and the rejection is observable through
 * [com.fem.linexa.service.runtime.WorkspaceHealthRegistry] instead of only in
 * logcat.
 */
class PRootLaunchPolicyEnforcementTest {

    @get:Rule
    val tmp = TemporaryFolder()

    private lateinit var prootDir: File
    private lateinit var harness: ProotRuntimeTestHarness

    @Before
    fun setUp() {
        ProotRuntimeTestHarness.resetSeccompMemo()
        val root = tmp.newFolder("fake-proot-root")
        prootDir = FakeProot.install(root, FakeProot.Scenario.CLEAN_ALWAYS)
        harness = ProotRuntimeTestHarness(
            prootDir = prootDir,
            filesDir = tmp.newFolder("files"),
            cacheDir = tmp.newFolder("cache")
        )
        harness.create()
        // The seccomp probe is a real (fake) PRoot launch. Marking it done keeps
        // the invocation log limited to the launch under test.
        ProotRuntimeTestHarness.markSeccompProbeDone()
        File(harness.filesDir, "shared/shared").mkdirs()
    }

    @After
    fun tearDown() {
        DebugCapture.resetForTesting()
        runBlocking { harness.runtime.stopAllDaemons("ws-1") }
        ProotRuntimeTestHarness.resetSeccompMemo()
    }

    private fun writeConfig(workspaceId: String, yaml: String) {
        val dir = File(harness.filesDir, "workspaces/$workspaceId")
        dir.mkdirs()
        File(dir, "config.yaml").writeText(yaml)
    }

    /**
     * The harness maps `getExternalFilesDir(null)` to `{filesDir}/shared`, and
     * the launcher's Shared Storage source appends `shared`, so the launch
     * policy's allowlist is `{filesDir}/shared/shared`.
     */
    private fun allowedBindHost(name: String): File =
        File(harness.filesDir, "shared/shared/$name").apply { mkdirs() }

    private fun canonicalPath(file: File): String = file.toPath().toRealPath().toString()

    private fun rootfsWithShell(): File {
        val rootfs = harness.fakeRootfs()
        val etc = File(rootfs, "etc").apply { mkdirs() }
        File(etc, "passwd").writeText(
            "root:x:0:0:root:/root:/bin/bash\n" +
                "linexa:x:1000:1000:Linexa User:/home/linexa:/bin/bash\n"
        )
        File(etc, "group").writeText("root:x:0:\nlinexa:x:1000:\n")
        File(etc, "shadow").writeText(
            "root:*:19000:0:99999:7:::\nlinexa:*:19000:0:99999:7:::\n"
        )
        val shell = File(rootfs, "bin/sh")
        shell.parentFile?.mkdirs()
        shell.writeText("#!/bin/sh\n")
        check(shell.setExecutable(true)) { "could not chmod +x $shell" }
        return rootfs
    }

    private fun openTerminal(workspaceId: String = "ws-1"): List<String> {
        runBlocking {
            harness.runtime.openTerminal(
                workspaceId,
                rootfsWithShell().absolutePath,
                DEFAULT_TERMINAL_ID,
                asRoot = false
            )
        }
        return harness.createCalls.single().args
    }

    private fun launchPolicyDegradations(workspaceId: String = "ws-1") =
        harness.healthRegistry.degradations(workspaceId)
            .filter { it.component == "launch-policy" }

    /**
     * The guest probe passes its script as ONE `/bin/sh -c <script>` argv
     * element, so the fake's `argv[N]=` parser keeps only the script's first
     * line. Identify the probe block by its raw text, then map it back to the
     * parsed invocation so the bind assertions can use real argv tokens.
     */
    private fun probeInvocations(): List<FakeProot.Invocation> {
        val numbers = FakeProot.rawInvocations(prootDir)
            .filter { it.contains("guest OK dir") || it.contains("guest MISSING") }
            .mapNotNull { block ->
                Regex("^\\s*(\\d+)").find(block)?.groupValues?.get(1)?.toIntOrNull()
            }
            .toSet()
        return FakeProot.invocations(prootDir).filter { it.number in numbers }
    }

    /** The fake writes its log from the spawned script, so a just-started daemon is a race. */
    private fun awaitInvocations(min: Int, timeoutMs: Long = 10_000): List<FakeProot.Invocation> {
        val deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadlineNanos) {
            val invocations = FakeProot.invocations(prootDir)
            if (invocations.size >= min) return invocations
            Thread.sleep(50)
        }
        error(
            "fake proot did not record $min invocation(s) within ${timeoutMs}ms; " +
                "log was: ${FakeProot.readLog(prootDir)}"
        )
    }

    // ── Terminal / exec / daemon: same decision, same argv discipline ───

    @Test
    fun terminalKeepsTheAllowedBindAndDropsTheUnsafeOne() {
        harness.workspaceRepository.add(buildWorkspaceMetadata("ws-1"))
        val allowed = allowedBindHost("project")
        writeConfig(
            "ws-1",
            """
            linexa:
              launch:
                bindMounts:
                  - host: ${allowed.absolutePath}
                    guest: /mnt/project
                  - host: /proc/self
                    guest: /mnt/proc
            """.trimIndent()
        )

        val args = openTerminal()

        assertTrue(
            "the allowlisted bind must reach the terminal argv",
            args.contains("${canonicalPath(allowed)}:/mnt/project")
        )
        assertFalse(
            "the denied bind must never reach the terminal argv",
            args.any { it.endsWith(":/mnt/proc") }
        )
        val degraded = launchPolicyDegradations()
        assertTrue(
            "the denial must be observable through the health registry",
            degraded.any { it.detail.contains("BIND_SOURCE_DENIED_ROOT") }
        )
    }

    @Test
    fun execKeepsTheAllowedBindAndDropsTheUnsafeOne() {
        harness.workspaceRepository.add(buildWorkspaceMetadata("ws-1"))
        val allowed = allowedBindHost("project")
        writeConfig(
            "ws-1",
            """
            linexa:
              launch:
                bindMounts:
                  - host: ${allowed.absolutePath}
                    guest: /mnt/project
                  - host: /proc/self
                    guest: /mnt/proc
            """.trimIndent()
        )

        runBlocking {
            harness.runtime.exec("ws-1", harness.fakeRootfs().absolutePath, "true")
        }

        val argv = FakeProot.invocations(prootDir).single().argv
        assertTrue(
            "the allowlisted bind must reach the exec argv",
            argv.contains("${canonicalPath(allowed)}:/mnt/project")
        )
        assertFalse(
            "the denied bind must never reach the exec argv",
            argv.any { it.endsWith(":/mnt/proc") }
        )
        assertTrue(
            launchPolicyDegradations().any { it.detail.contains("BIND_SOURCE_DENIED_ROOT") }
        )
    }

    @Test
    fun daemonKeepsTheAllowedBindAndDropsTheUnsafeOne() {
        harness.workspaceRepository.add(buildWorkspaceMetadata("ws-1"))
        val allowed = allowedBindHost("project")
        writeConfig(
            "ws-1",
            """
            linexa:
              launch:
                bindMounts:
                  - host: ${allowed.absolutePath}
                    guest: /mnt/project
                  - host: /proc/self
                    guest: /mnt/proc
            """.trimIndent()
        )

        runBlocking {
            harness.runtime.startDaemon("ws-1", harness.fakeRootfs().absolutePath, "xvnc", "Xvnc :1")
        }

        val argv = awaitInvocations(min = 1).single().argv
        assertTrue(
            "the allowlisted bind must reach the daemon argv",
            argv.contains("${canonicalPath(allowed)}:/mnt/project")
        )
        assertFalse(
            "the denied bind must never reach the daemon argv",
            argv.any { it.endsWith(":/mnt/proc") }
        )
        assertTrue(
            launchPolicyDegradations().any { it.detail.contains("BIND_SOURCE_DENIED_ROOT") }
        )
    }

    @Test
    fun aRestrictedProfileDropsAnOtherwiseValidBindOnEveryLaunchPath() {
        harness.workspaceRepository.add(
            buildWorkspaceMetadata(
                "ws-1",
                attributes = WorkspaceAccessPolicy.attributesFor(WorkspaceAccessProfile.RESTRICTED)
            )
        )
        val allowed = allowedBindHost("project")
        writeConfig(
            "ws-1",
            """
            linexa:
              launch:
                bindMounts:
                  - host: ${allowed.absolutePath}
                    guest: /mnt/project
            """.trimIndent()
        )

        val terminalArgs = openTerminal()
        runBlocking {
            harness.runtime.exec("ws-1", harness.fakeRootfs().absolutePath, "true")
        }
        runBlocking {
            harness.runtime.startDaemon("ws-1", harness.fakeRootfs().absolutePath, "xvnc", "Xvnc :1")
        }

        assertFalse(
            "the terminal must not receive a profile-denied bind",
            terminalArgs.any { it.endsWith(":/mnt/project") }
        )
        val invocations = awaitInvocations(min = 2)
        invocations.forEach { invocation ->
            assertFalse(
                "exec/daemon must not receive a profile-denied bind: ${invocation.argv}",
                invocation.argv.any { it.endsWith(":/mnt/project") }
            )
        }
        assertTrue(
            "the profile denial must be observable",
            launchPolicyDegradations().any { it.detail.contains("BIND_DENIED_BY_PROFILE") }
        )
    }

    // ── Guest probe: must not exceed the real launch's host access ──

    @Test
    fun probeDoesNotMountSharedStorageWhenTheToggleIsOff() {
        harness.workspaceRepository.add(
            buildWorkspaceMetadata("ws-1", featureToggles = mapOf("storage" to false))
        )
        DebugCapture.setEnabled(true)

        val terminalArgs = openTerminal()
        val probes = probeInvocations()

        assertFalse(
            "the terminal must not bind /mnt/shared when storage is off",
            terminalArgs.any { it.endsWith(":/mnt/shared") }
        )
        assertTrue("the forensic probe must have run", probes.isNotEmpty())
        probes.forEach { probe ->
            assertFalse(
                "the probe must not mount a host path the launch does not",
                probe.argv.any { it.endsWith(":/mnt/shared") }
            )
            // Required Runtime binds are not permissions and must survive.
            assertTrue(probe.argv.contains("/dev"))
            assertTrue(probe.argv.contains("/proc"))
            assertTrue(probe.argv.contains("/sys"))
        }
    }

    @Test
    fun probeDoesNotReplayARejectedCustomBind() {
        harness.workspaceRepository.add(buildWorkspaceMetadata("ws-1"))
        writeConfig(
            "ws-1",
            """
            linexa:
              launch:
                bindMounts:
                  - host: /proc/self
                    guest: /mnt/proc
            """.trimIndent()
        )
        DebugCapture.setEnabled(true)

        openTerminal()
        val probes = probeInvocations()

        assertTrue("the forensic probe must have run", probes.isNotEmpty())
        probes.forEach { probe ->
            assertFalse(
                "a rejected bind must not reappear in the probe",
                probe.argv.any { it.endsWith(":/mnt/proc") }
            )
            assertTrue(probe.argv.contains("/dev"))
            assertTrue(probe.argv.contains("/proc"))
            assertTrue(probe.argv.contains("/sys"))
        }
    }

    @Test
    fun aCleanPolicyLeavesTheLaunchPolicyComponentHealthy() {
        harness.workspaceRepository.add(buildWorkspaceMetadata("ws-1"))

        openTerminal()

        assertTrue(
            "a normal Legacy launch must not leave a launch-policy degradation",
            launchPolicyDegradations().isEmpty()
        )
    }
}
