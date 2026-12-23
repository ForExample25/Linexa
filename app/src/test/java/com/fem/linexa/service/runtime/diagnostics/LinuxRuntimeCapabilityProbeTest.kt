package com.fem.linexa.service.runtime.diagnostics

import com.fem.linexa.domain.runtime.CapabilityGroup
import com.fem.linexa.domain.runtime.CapabilityStatus
import com.fem.linexa.domain.runtime.CleanupStatus
import com.fem.linexa.domain.runtime.LinuxRuntimeCapabilityReportCodec
import com.fem.linexa.domain.runtime.ProbeClock
import com.fem.linexa.domain.runtime.ProbeCommandResult
import com.fem.linexa.domain.runtime.ProbeCommandRunner
import com.fem.linexa.domain.runtime.ProbeFileSystem
import com.fem.linexa.domain.runtime.ProbeResult
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

class LinuxRuntimeCapabilityProbeTest {

    private class FakeFs(
        files: Map<String, String> = emptyMap(),
        dirs: Set<String> = emptySet(),
        names: Map<String, List<String>> = emptyMap(),
        private val deleteSucceeds: Boolean = true
    ) : ProbeFileSystem {
        private val files = files.toMutableMap()
        private val dirs = dirs.toMutableSet()
        private val names = names.toMutableMap()
        var createdPath: String? = null
        val deleted = mutableListOf<String>()

        override fun exists(path: String): Boolean =
            files.containsKey(path) || dirs.contains(path) || names.containsKey(path)

        override fun isDirectory(path: String): Boolean = dirs.contains(path)

        override fun readText(path: String, maxBytes: Int): String? = files[path]?.take(maxBytes)

        override fun list(path: String, maxEntries: Int): List<String>? = names[path]?.take(maxEntries)

        override fun createDisposableDir(prefix: String): String? =
            "/app-cache/$prefix-1".also { createdPath = it }

        override fun deleteDisposableDir(path: String): Boolean {
            deleted += path
            return deleteSucceeds
        }
    }

    private class FakeRunner : ProbeCommandRunner {
        val calls = mutableListOf<List<String>>()
        var handler: (List<String>) -> ProbeCommandResult = {
            ProbeCommandResult(1, "", "not found", thrown = null)
        }

        override fun run(argv: List<String>, timeoutMs: Long, maxOutputBytes: Int): ProbeCommandResult {
            calls += argv
            return handler(argv)
        }
    }

    private object FixedClock : ProbeClock {
        override fun nowMillis(): Long = 1_700_000_000_000L
    }

    private fun statusText(
        uid: String = "u0_a511\t10145\t10145\t10145",
        gid: String = "10145\t10145\t10145\t10145",
        seccomp: String = "2",
        capEff: String = "00000000000404c5",
        noNewPrivs: String = "0"
    ) = buildString {
        appendLine("Uid:\t$uid")
        appendLine("Gid:\t$gid")
        appendLine("Seccomp:\t$seccomp")
        appendLine("CapEff:\t$capEff")
        appendLine("NoNewPrivs:\t$noNewPrivs")
    }

    private fun baseFs(
        extraFiles: Map<String, String> = emptyMap(),
        extraDirs: Set<String> = emptySet(),
        extraNames: Map<String, List<String>> = emptyMap(),
        deleteSucceeds: Boolean = true
    ): FakeFs = FakeFs(
        files = mapOf(
            "/proc/self/status" to statusText(),
            "/proc/version" to "Linux version 6.1.0-android12 (build) #1 SMP",
            "/proc/self/mountinfo" to "1 1 0:1 / / rw\n2 1 0:2 /dev /dev rw",
            "/sys/fs/selinux/enforce" to "1",
            "/sys/fs/cgroup/cgroup.controllers" to "cpuset cpu io memory pids"
        ) + extraFiles,
        dirs = setOf("/sys/fs/cgroup") + extraDirs,
        names = mapOf("/proc/self/ns" to listOf("user", "mnt", "pid", "net", "ipc", "uts")) + extraNames,
        deleteSucceeds = deleteSucceeds
    )

    private fun probe(
        fs: FakeFs,
        runner: FakeRunner,
        privileged: Boolean = false
    ) = LinuxRuntimeCapabilityProbe(
        fs = fs,
        runner = runner,
        clock = FixedClock,
        deviceContext = ProbeDeviceContext(sdk = 34, abi = "arm64-v8a", disposableRoot = "/app-cache"),
        allowPrivilegedExecution = privileged
    )

    private fun result(
        report: com.fem.linexa.domain.runtime.LinuxRuntimeCapabilityReport,
        capability: String
    ) = report.results.single { it.capability == capability }

    @Test
    fun `default read only run executes no privileged command`() {
        val fs = baseFs(
            extraFiles = mapOf("/system/bin/su" to "binary", "/system/bin/unshare" to "binary")
        )
        val runner = FakeRunner()
        val report = probe(fs, runner).run()

        assertTrue("no command may run by default", runner.calls.isEmpty())
        assertEquals(ProbeResult.NOT_TESTED, result(report, "root.execution").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "namespace.user.create").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "probe.disposable_scratch").result)
        assertEquals(CapabilityStatus.NOT_TESTED, result(report, "root.execution").status)
    }

    @Test
    fun `missing su binary is fail and is not proof of root access`() {
        val runner = FakeRunner()
        val report = probe(baseFs(), runner).run()

        val binary = result(report, "root.binary")
        assertEquals(ProbeResult.FAIL, binary.result)
        assertEquals(CapabilityStatus.UNAVAILABLE, binary.status)
        assertTrue(binary.reason!!.contains("not found"))
        assertEquals(ProbeResult.NOT_TESTED, result(report, "root.execution").result)
    }

    @Test
    fun `su uid zero is pass only when an id is actually observed`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(0, "0\n", "") }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        assertEquals(listOf(listOf("/system/bin/su", "-c", "id -u")), runner.calls)
        val execution = result(report, "root.execution")
        assertEquals(ProbeResult.PASS, execution.result)
        assertTrue(execution.executed)
        assertTrue(execution.evidence.any { it.contains("uid=0") })
    }

    @Test
    fun `permission denied is blocked not unavailable`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(1, "", "su: Permission denied") }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        val execution = result(report, "root.execution")
        assertEquals(ProbeResult.BLOCKED, execution.result)
        assertEquals(CapabilityStatus.PERMISSION_DENIED, execution.status)
        assertTrue(execution.reason!!.contains("permission denied"))
    }

    @Test
    fun `root authorization requirement is reported as blocked`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(1, "", "su: authorization failed") }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        assertEquals(ProbeResult.BLOCKED, result(report, "root.execution").result)
        assertTrue(result(report, "root.execution").reason!!.contains("authorization"))
    }

    @Test
    fun `unsupported syscall is unknown not unavailable`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(1, "", "unshare: Function not implemented (ENOSYS)") }
        }
        val fs = baseFs(
            extraFiles = mapOf("/system/bin/unshare" to "binary", "/system/bin/true" to "binary")
        )
        val report = probe(fs, runner, privileged = true).run()

        val creation = result(report, "namespace.user.create")
        assertEquals(ProbeResult.UNKNOWN, creation.result)
        assertEquals(CapabilityStatus.UNKNOWN, creation.status)
        assertTrue(creation.reason!!.contains("ENOSYS"))
        assertNotEquals(CapabilityStatus.UNAVAILABLE, report.groupStatus(CapabilityGroup.NAMESPACES))
    }

    @Test
    fun `missing utility is fail and distinct from unsupported syscall`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(127, "", "su: not found") }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        val execution = result(report, "root.execution")
        assertEquals(ProbeResult.FAIL, execution.result)
        assertTrue(execution.reason!!.contains("utility not found"))
    }

    @Test
    fun `timeout is unknown and records forced termination`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(null, "partial", "", timedOut = true) }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        val execution = result(report, "root.execution")
        assertEquals(ProbeResult.UNKNOWN, execution.result)
        assertTrue(execution.executed)
        assertTrue(execution.reason!!.contains("timed out"))
        assertTrue(execution.evidence.any { it.contains("partial") })
    }

    @Test
    fun `partial or missing output is unknown not pass`() {
        val runner = FakeRunner().apply {
            handler = { ProbeCommandResult(0, "", "") }
        }
        val report = probe(baseFs(mapOf("/system/bin/su" to "binary")), runner, privileged = true).run()

        val execution = result(report, "root.execution")
        assertEquals(ProbeResult.UNKNOWN, execution.result)
        assertTrue(execution.reason!!.contains("no parseable uid"))
    }

    @Test
    fun `cleanup failure is recorded and never hidden`() {
        val fs = baseFs(deleteSucceeds = false)
        val report = probe(fs, FakeRunner(), privileged = true).run()

        val scratch = result(report, "probe.disposable_scratch")
        assertEquals(CleanupStatus.FAILED, scratch.cleanup)
        assertEquals(ProbeResult.UNKNOWN, scratch.result)
        assertTrue(scratch.executed)
        assertTrue(scratch.reason!!.contains("cleanup failed"))
        assertEquals(listOf(fs.createdPath), fs.deleted)
    }

    @Test
    fun `successful cleanup is reported as clean`() {
        val fs = baseFs(deleteSucceeds = true)
        val report = probe(fs, FakeRunner(), privileged = true).run()

        val scratch = result(report, "probe.disposable_scratch")
        assertEquals(CleanupStatus.CLEAN, scratch.cleanup)
        assertEquals(ProbeResult.PASS, scratch.result)
    }

    @Test
    fun `chroot and mount syscalls are unknown without a native helper`() {
        val report = probe(baseFs(), FakeRunner()).run()
        assertEquals(ProbeResult.UNKNOWN, result(report, "chroot.syscall").result)
        assertEquals(ProbeResult.UNKNOWN, result(report, "mount.syscall").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "chroot.disposable_test").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "mount.private_namespace").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "cgroup.disposable_create").result)
    }

    @Test
    fun `namespace kernel exposure is observed but creation is not claimed`() {
        val report = probe(baseFs(), FakeRunner()).run()
        assertEquals(ProbeResult.PASS, result(report, "namespace.user.kernel").result)
        assertEquals(ProbeResult.NOT_TESTED, result(report, "namespace.user.create").result)
        assertEquals(ProbeResult.PASS, result(report, "namespace.pid.kernel").result)
    }

    @Test
    fun `device facts report real observations and unavailable values`() {
        val report = probe(baseFs(), FakeRunner()).run()
        assertEquals(34, report.device.sdk)
        assertEquals("arm64-v8a", report.device.abi)
        assertEquals("6.1.0-android12", report.device.kernelRelease)
        assertEquals(10145, report.device.effectiveUid)
        assertEquals("filter", report.device.seccompMode)
        assertEquals("enforcing", report.device.selinuxStatus)
        assertEquals("v2", report.device.cgroupVersion)
    }

    @Test
    fun `json report round trips through the strict codec`() {
        val report = probe(baseFs(), FakeRunner()).run()
        val json = LinuxRuntimeCapabilityReportCodec.encode(report)
        val decoded = LinuxRuntimeCapabilityReportCodec.decode(json)
        assertEquals(report, decoded)
        assertEquals(report.results.size, decoded.results.size)
    }

    @Test(expected = IllegalArgumentException::class)
    fun `json codec rejects malformed reports`() {
        LinuxRuntimeCapabilityReportCodec.decode("{ not json")
    }

    @Test
    fun `plain text export distinguishes every status and carries the caveat`() {
        val report = probe(baseFs(), FakeRunner()).run()
        val text = report.toPlainText()
        assertTrue(text.contains("=== Linux Runtime Capability Check ==="))
        assertTrue(text.contains("A successful probe does not guarantee a complete Linux container runtime."))
        assertTrue(text.contains("NOT_TESTED"))
        assertTrue(text.contains("UNKNOWN"))
        assertTrue(text.contains("PASS"))
        assertNotNull(text.lines().first { it.startsWith("Generated:") })
        assertFalse(text.contains("su: Permission denied"))
    }

    private fun assertNotEquals(unexpected: Any?, actual: Any?) {
        assertTrue("expected value not to be $unexpected but was $actual", unexpected != actual)
    }
}
