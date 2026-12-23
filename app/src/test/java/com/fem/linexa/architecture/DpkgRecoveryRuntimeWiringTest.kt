package com.fem.linexa.architecture

import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 *  source pins for the recovery command seam.
 *
 * `ContainerRuntime.execRecoveryCommand` is the only runtime path an explicit
 * recovery is allowed to use. If a future change makes it re-enter the
 * package queue or the automatic dpkg preflight, recovery would:
 *
 *  - self-deadlock on the `package.lock` the recovery service already holds;
 *  - create a second `PACKAGE_OPERATION` journal record for one recovery;
 *  - run `dpkg --configure -a` BEFORE `dpkg --audit`, making the read-only
 *    inspection mutate state and bypass the coordinator's consent gate.
 *
 * These pins fail loudly if any of the three happens.
 */
class DpkgRecoveryRuntimeWiringTest {

    private fun repoFile(relative: String): File {
        val file = File("src/main/java/com/fem/linexa/$relative")
        assertTrue("expected source file $relative to exist", file.exists())
        return file
    }

    @Test
    fun recoveryExecBypassesThePackageQueueAndPreflight() {
        val runtime = repoFile("service/runtime/container/PRootContainerRuntime.kt").readText()

        val recoveryOverride = runtime.substringAfter("override suspend fun execRecoveryCommand")
            .substringBefore("recoveryOwned = true", missingDelimiterValue = "")
        assertTrue(
            "execRecoveryCommand must pass recoveryOwned = true",
            recoveryOverride.isNotEmpty()
        )
        assertTrue(
            "execRecoveryCommand must not open a package-operation journal record",
            !recoveryOverride.contains("operationId")
        )

        val recoveryBranch = runtime.substringAfter("if (recoveryOwned) {")
            .substringBefore("ensureAptLockWait")
        assertTrue(
            "the recovery-owned branch must skip the automatic dpkg preflight",
            recoveryBranch.contains("recovery-owned command")
        )
        assertTrue(
            "the package queue must be gated on !recoveryOwned",
            runtime.contains("if (!recoveryOwned && isPackageOperation(effectiveCommand))")
        )
    }

    @Test
    fun automaticRepairPathsAreIdentityGated() {
        val runtime = repoFile("service/runtime/container/PRootContainerRuntime.kt").readText()

        assertTrue(
            "the terminal-open preflight must consult the identity gate",
            runtime.contains(
                "val automaticRepairTrusted =\n" +
                    "                !dpkgReport.needsConfigure || automaticRepairIdentityVerified(workspaceId, rootfsPath)"
            )
        )
        assertTrue(
            "the exec path must consult the identity gate",
            runtime.contains(
                "else if (!automaticRepairIdentityVerified(workspaceId, rootfsPath))"
            )
        )
        assertTrue(
            "an unverified identity must defer, not repair",
            runtime.contains("dpkg --configure -a preflight BLOCKED for \$workspaceId")
        )
    }

    @Test
    fun recoveryServiceOwnsThePackageLockAndNeverForces() {
        val service = repoFile("service/rootfs/integrity/DpkgRecoveryService.kt").readText()

        assertTrue(
            "recovery must take the canonical package lock non-blockingly",
            service.contains("lock.tryAcquire()")
        )
        assertTrue(
            "recovery must never delete a native lock",
            !service.contains("Files.delete(")
        )

        val coordinator = repoFile("service/rootfs/integrity/DpkgRecovery.kt").readText()
        assertTrue(
            "the coordinator's only repair command stays dpkg --configure -a",
            coordinator.contains(
                "val CONFIGURE_PENDING = listOf(\"dpkg\", \"--configure\", \"-a\")"
            )
        )
        assertTrue(
            "the coordinator's read-only inspection stays dpkg --audit",
            coordinator.contains("val AUDIT = listOf(\"dpkg\", \"--audit\")")
        )
        assertTrue(
            "no force flag may be introduced as an executed command",
            !coordinator.contains("\"--force")
        )
    }

    @Test
    fun automaticPreflightIsDocumentedAsResidual() {
        val runtime = repoFile("service/runtime/container/PRootContainerRuntime.kt").readText()
        assertTrue(
            "the residual automatic preflight must keep its gate comment",
            runtime.contains("residual repair path")
        )
    }
}
